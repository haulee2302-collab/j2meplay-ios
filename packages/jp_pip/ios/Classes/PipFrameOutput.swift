import AVFoundation
import CoreMedia
import CoreVideo
import Foundation

// The native renderers share Flutter's published IOSurface with PiP.
public enum JpPipFrames {
    private static let lock = NSLock()
    private static weak var output: PipFrameOutput?

    static func attach(_ presenter: PipFrameOutput?) {
        lock.lock()
        output = presenter
        lock.unlock()
    }

    public static func offer(_ pixel: CVPixelBuffer, textureId: Int64) {
        lock.lock()
        let presenter = output
        lock.unlock()
        presenter?.offer(pixel, textureId: textureId)
    }
}

final class PipFrameOutput {
    private let layer: AVSampleBufferDisplayLayer
    private let renderer: AVQueuedSampleBufferRendering
    private let queue: DispatchQueue
    private let lock = NSLock()
    private var source: Int64?
    private var pending: CVPixelBuffer?
    private var scheduled = false
    private var stopped = false

    // Only used on the presentation queue.
    private var nextFrame = DispatchTime.now()
    private var format: CMVideoFormatDescription?

    init(layer: AVSampleBufferDisplayLayer) {
        self.layer = layer
        if #available(iOS 17.0, *) {
            renderer = layer.sampleBufferRenderer
            queue = DispatchQueue(label: "jp.pip.present", qos: .userInitiated)
        } else {
            renderer = layer
            queue = .main
        }
    }

    func selectTexture(_ id: Int64?) {
        lock.lock()
        if source != id {
            source = id
            pending = nil
        }
        lock.unlock()
    }

    func offer(_ pixel: CVPixelBuffer, textureId: Int64?) {
        lock.lock()
        guard !stopped, source == textureId else {
            lock.unlock()
            return
        }
        pending = pixel
        guard !scheduled else {
            lock.unlock()
            return
        }
        scheduled = true
        lock.unlock()
        queue.async { [weak self] in self?.drain() }
    }

    func stop() {
        lock.lock()
        stopped = true
        pending = nil
        lock.unlock()
        // Finish any enqueue before the owner removes the layer.
        if #available(iOS 17.0, *) { queue.sync {} }
    }

    private func drain() {
        lock.lock()
        guard !stopped, pending != nil else {
            scheduled = false
            lock.unlock()
            return
        }
        lock.unlock()

        let now = DispatchTime.now()
        if now < nextFrame {
            queue.asyncAfter(deadline: nextFrame) { [weak self] in self?.drain() }
            return
        }
        if !readyForFrame() {
            queue.asyncAfter(deadline: now + .milliseconds(16)) { [weak self] in self?.drain() }
            return
        }

        lock.lock()
        let pixel = pending
        pending = nil
        lock.unlock()
        if let pixel = pixel {
            autoreleasepool { enqueue(pixel) }
            nextFrame = now + .nanoseconds(16_666_666)
        }
        queue.async { [weak self] in self?.drain() }
    }

    private func readyForFrame() -> Bool {
        if #available(iOS 17.0, *), let video = renderer as? AVSampleBufferVideoRenderer {
            if video.requiresFlushToResumeDecoding { video.flush() }
        } else if layer.status == .failed {
            layer.flush()
        }
        return renderer.isReadyForMoreMediaData
    }

    private func enqueue(_ pixel: CVPixelBuffer) {
        if format.map({ CMVideoFormatDescriptionMatchesImageBuffer($0, imageBuffer: pixel) }) != true {
            var matching: CMVideoFormatDescription?
            guard CMVideoFormatDescriptionCreateForImageBuffer(
                allocator: kCFAllocatorDefault, imageBuffer: pixel,
                formatDescriptionOut: &matching) == noErr else { return }
            format = matching
        }
        guard let description = format else { return }
        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
            decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReadyWithImageBuffer(
            allocator: kCFAllocatorDefault, imageBuffer: pixel,
            formatDescription: description, sampleTiming: &timing,
            sampleBufferOut: &sample) == noErr, let sample = sample else { return }
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true),
           CFArrayGetCount(attachments) > 0 {
            let first = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(first,
                Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        renderer.enqueue(sample)
    }
}
