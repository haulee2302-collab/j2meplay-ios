import Flutter
import UIKit
import Metal
import CoreVideo
import CoreText

private enum JpcError: Error {
    case invalid(String)
}

// Flutter lấy pixel buffer trên raster thread. Chỉ công bố buffer đã render
// xong; pool không tái sử dụng buffer khi Flutter vẫn đang giữ tham chiếu.
private final class JpcTexture: NSObject, FlutterTexture {
    private let lock = NSLock()
    private var latest: CVPixelBuffer?

    func publish(_ buffer: CVPixelBuffer) {
        lock.lock()
        latest = buffer
        lock.unlock()
    }

    func copyPixelBuffer() -> Unmanaged<CVPixelBuffer>? {
        lock.lock()
        defer { lock.unlock() }
        guard let buffer = latest else { return nil }
        return Unmanaged.passRetained(buffer)
    }
}

// Local MIDP already draws BGRA pixels in Dart. Upload them directly to a
// reusable IOSurface pool without passing through the rental stream decoder.
private final class LocalTexture {
    let texture = JpcTexture()
    private let pool: CVPixelBufferPool
    private let allocationLimit = [kCVPixelBufferPoolAllocationThresholdKey as String: 4] as CFDictionary
    private var writable: CVPixelBuffer?
    private var readable: CVPixelBuffer?
    private(set) var stride = 0
    var onFrame: (() -> Void)?

    init(width: Int, height: Int) throws {
        let attributes: [String: Any] = [
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height,
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferIOSurfacePropertiesKey as String: [:],
            kCVPixelBufferMetalCompatibilityKey as String: true
        ]
        var made: CVPixelBufferPool?
        guard CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attributes as CFDictionary, &made) == kCVReturnSuccess,
              let made = made else { throw JpcError.invalid("Unable to create MIDP texture buffer pool") }
        pool = made
    }

    func acquire() -> UnsafeMutableRawPointer? {
        stride = -1
        guard writable == nil else { return nil }
        var pixel: CVPixelBuffer?
        let status = CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(
            kCFAllocatorDefault, pool, allocationLimit, &pixel)
        if status == kCVReturnWouldExceedAllocationThreshold {
            stride = 0
            return nil
        }
        guard status == kCVReturnSuccess, let pixel = pixel,
              CVPixelBufferLockBaseAddress(pixel, []) == kCVReturnSuccess else { return nil }
        guard let base = CVPixelBufferGetBaseAddress(pixel) else {
            CVPixelBufferUnlockBaseAddress(pixel, [])
            return nil
        }
        writable = pixel
        stride = CVPixelBufferGetBytesPerRow(pixel)
        return base
    }

    func acquireLatest() -> UnsafeMutableRawPointer? {
        stride = -1
        guard readable == nil,
              let pixel = texture.copyPixelBuffer()?.takeRetainedValue(),
              CVPixelBufferLockBaseAddress(pixel, .readOnly) == kCVReturnSuccess else { return nil }
        guard let base = CVPixelBufferGetBaseAddress(pixel) else {
            CVPixelBufferUnlockBaseAddress(pixel, .readOnly)
            return nil
        }
        readable = pixel
        stride = CVPixelBufferGetBytesPerRow(pixel)
        return base
    }

    func finishRead() {
        guard let pixel = readable else { return }
        readable = nil
        CVPixelBufferUnlockBaseAddress(pixel, .readOnly)
    }

    func finish(publish: Bool) {
        guard let pixel = writable else { return }
        writable = nil
        CVPixelBufferUnlockBaseAddress(pixel, [])
        if publish {
            texture.publish(pixel)
            onFrame?()
        }
    }
}

// Pass callable C ABI addresses once during registration. Each borrowed buffer
// is acquired and finished synchronously by Dart before it can close the texture.
private let acquireLocal: @convention(c) (UnsafeRawPointer, Int32) -> UnsafeMutableRawPointer? = {
    let local = Unmanaged<LocalTexture>.fromOpaque($0).takeUnretainedValue()
    return $1 == 0 ? local.acquire() : local.acquireLatest()
}
private let localStride: @convention(c) (UnsafeRawPointer) -> Int = {
    Unmanaged<LocalTexture>.fromOpaque($0).takeUnretainedValue().stride
}
private let finishLocal: @convention(c) (UnsafeRawPointer, Int32) -> Void = {
    let local = Unmanaged<LocalTexture>.fromOpaque($0).takeUnretainedValue()
    if $1 < 0 {
        local.finishRead()
    } else {
        local.finish(publish: $1 != 0)
    }
}

#if JP_MINIJVM
private let nativeAcquire: @convention(c) (UnsafeRawPointer?, Int32) -> UnsafeMutablePointer<UInt8>? = {
    guard let handle = $0 else { return nil }
    return acquireLocal(handle, $1)?.assumingMemoryBound(to: UInt8.self)
}
private let nativeStride: @convention(c) (UnsafeRawPointer?) -> Int = {
    guard let handle = $0 else { return 0 }
    return localStride(handle)
}
private let nativeFinish: @convention(c) (UnsafeRawPointer?, Int32) -> Void = {
    guard let handle = $0 else { return }
    finishLocal(handle, $1)
}

private final class NativeMidlet {
    let id: Int64
    let texture: LocalTexture
    let screen: OpaquePointer
    var stopping = false
    var finished: Int32?
    var stopResults: [FlutterResult] = []
    var lastScreen: String?

    init(id: Int64, texture: LocalTexture, screen: OpaquePointer) {
        self.id = id
        self.texture = texture
        self.screen = screen
    }

    deinit { jp_play_screen_destroy(screen) }
}
#endif

public final class JpJpcPlugin: NSObject, FlutterPlugin {
    private let registry: FlutterTextureRegistry
    private let initQueue = DispatchQueue(label: "jp.jpc.metal.init", qos: .userInitiated)
    private var context: MetalContext?
    private var sessions: [Int64: MetalSession] = [:]
    private var localTextures: [Int64: LocalTexture] = [:]
#if JP_MINIJVM
    private let nativeQueue = DispatchQueue(label: "jp.minijvm.midlet", qos: .userInitiated, attributes: .concurrent)
    private var nativeMidlets: [Int64: NativeMidlet] = [:]
#endif

    private init(registry: FlutterTextureRegistry) {
        self.registry = registry
    }

    public static func register(with registrar: FlutterPluginRegistrar) {
        let channel = FlutterMethodChannel(name: "jp_jpc", binaryMessenger: registrar.messenger())
        let plugin = JpJpcPlugin(registry: registrar.textures())
        registrar.addMethodCallDelegate(plugin, channel: channel)
    }

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        switch call.method {
#if JP_MINIJVM
        case "startNative":
            startNative(call.arguments, result: result)
        case "nativeStatus":
            guard let midlet = nativeSession(call.arguments) else { result(nil); return }
            if let exitCode = midlet.finished {
                result(["exit": Int(exitCode)])
            } else {
                var status: [String: Any] = ["frame": midlet.texture.hasPixels]
                let snapshot: String?
                if let raw = jp_play_screen_copy(midlet.screen) {
                    snapshot = String(validatingUTF8: raw)
                    jp_play_screen_free(raw)
                } else {
                    snapshot = nil
                }
                if snapshot != midlet.lastScreen {
                    midlet.lastScreen = snapshot
                    status["screen"] = snapshot.map { $0 as Any } ?? NSNull()
                }
                result(status)
            }
        case "nativeScreenInput":
            guard let args = call.arguments as? [Any], args.count == 2,
                  let midlet = nativeSession(args[0]), !midlet.stopping,
                  midlet.finished == nil, let event = args[1] as? String else {
                result(false)
                return
            }
            result(jp_play_screen_post(midlet.screen, event) != 0)
        case "nativePixels":
            result(nativeSession(call.arguments)?.texture.snapshot())
        case "nativeVisible":
            if let args = call.arguments as? [Int], args.count == 2,
               let midlet = nativeSession(args[0]), !midlet.stopping {
                jp_play_screen_visible(midlet.screen, args[1] == 0 ? 0 : 1)
            }
            result(nil)
        case "nativeInput":
            if let args = call.arguments as? [Int], args.count == 4,
               let type = Int32(exactly: args[1]), let x = Int32(exactly: args[2]),
               let y = Int32(exactly: args[3]), let midlet = nativeSession(args[0]),
               !midlet.stopping && midlet.finished == nil {
                if type >= 3 { jp_play_input_post(midlet.screen, type, 0, 0, x) }
                else { jp_play_input_post(midlet.screen, type, x, y, 0) }
            }
            result(nil)
        case "stopNative":
            guard let midlet = nativeSession(call.arguments) else { result(nil); return }
            midlet.stopping = true
            if midlet.finished != nil {
                removeNative(midlet)
                result(nil)
            } else {
                midlet.stopResults.append(result)
                jp_play_screen_stop(midlet.screen)
            }
#endif
        case "createLocal":
            guard let args = call.arguments as? [Int], args.count == 2,
                  args[0] > 0, args[1] > 0,
                  args[0] <= Int(Int32.max), args[1] <= Int(Int32.max),
                  args[0] <= Int.max / 4 / args[1] else {
                result(failure(JpcError.invalid("Invalid MIDP texture size")))
                return
            }
            do {
                let local = try LocalTexture(width: args[0], height: args[1])
                let id = registry.register(local.texture)
                guard id >= 0 else { throw JpcError.invalid("Unable to register MIDP texture") }
                localTextures[id] = local
                local.onFrame = { [weak self, weak local] in
                    DispatchQueue.main.async { [weak self, weak local] in
                        guard let self = self, let local = local,
                              self.localTextures[id] === local else { return }
                        self.registry.textureFrameAvailable(id)
                    }
                }
                result([
                    id,
                    Int64(Int(bitPattern: Unmanaged.passUnretained(local).toOpaque())),
                    unsafeBitCast(acquireLocal, to: Int64.self),
                    unsafeBitCast(localStride, to: Int64.self),
                    unsafeBitCast(finishLocal, to: Int64.self)
                ])
            } catch {
                result(failure(error))
            }
        case "closeLocal":
            if let id = (call.arguments as? NSNumber)?.int64Value,
               localTextures.removeValue(forKey: id) != nil {
                registry.unregisterTexture(id)
            }
            result(nil)
        case "create":
            initQueue.async {
                do {
                    if self.context == nil { self.context = try MetalContext() }
                    let session = try MetalSession(self.context!)
                    DispatchQueue.main.async {
                        let id = self.registry.register(session.texture)
                        self.sessions[id] = session
                        result(id)
                    }
                } catch {
                    DispatchQueue.main.async { result(self.failure(error)) }
                }
            }
        case "render":
            guard let a = call.arguments as? [Any], a.count == 3,
                  let id = (a[0] as? NSNumber)?.int64Value,
                  let packets = a[1] as? [[Any]], (1...4).contains(packets.count),
                  let present = a[2] as? Bool, let session = sessions[id] else {
                result(FlutterError(code: "JPC_CLOSED", message: "Invalid batch or viewer closed", details: nil))
                return
            }
            session.worker.async {
                do {
                    try autoreleasepool {
                        try session.render(packets, present: present) { frame in
                            DispatchQueue.main.async {
                                guard self.sessions[id] === session else {
                                    result(FlutterError(code: "JPC_CLOSED", message: "Viewer closed", details: nil))
                                    return
                                }
                                switch frame {
                                case .success(let output):
                                    if let pixel = output.pixel {
                                        session.texture.publish(pixel)
                                        self.registry.textureFrameAvailable(id)
                                    }
                                    result([output.width, output.height, output.pixel != nil] as [Any])
                                case .failure(let error):
                                    result(self.failure(error))
                                }
                            }
                        }
                    }
                } catch {
                    DispatchQueue.main.async { result(self.failure(error)) }
                }
            }
        case "pipFrame":
            guard let id = (call.arguments as? NSNumber)?.int64Value,
                  let buffer = sessions[id]?.texture.copyPixelBuffer()?.takeRetainedValue() else {
                result(nil)
                return
            }
            DispatchQueue.global(qos: .userInitiated).async {
                let frame = Self.copyPipFrame(buffer)
                DispatchQueue.main.async { result(frame) }
            }
        case "close":
            if let id = (call.arguments as? NSNumber)?.int64Value,
               sessions.removeValue(forKey: id) != nil {
                registry.unregisterTexture(id)
            }
            result(nil)
        default:
            result(FlutterMethodNotImplemented)
        }
    }

    private static func copyPipFrame(_ buffer: CVPixelBuffer) -> [Any]? {
        guard CVPixelBufferLockBaseAddress(buffer, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(buffer, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(buffer) else { return nil }
        let width = CVPixelBufferGetWidth(buffer)
        let height = CVPixelBufferGetHeight(buffer)
        let stride = CVPixelBufferGetBytesPerRow(buffer)
        let rowBytes = width * 4
        var data = Data(count: rowBytes * height)
        data.withUnsafeMutableBytes { (bytes: UnsafeMutableRawBufferPointer) in
            guard let dest = bytes.baseAddress else { return }
            for y in 0..<height {
                dest.advanced(by: y * rowBytes).copyMemory(from: base.advanced(by: y * stride),
                                                          byteCount: rowBytes)
            }
        }
        return [width, height, FlutterStandardTypedData(bytes: data)]
    }

    private func failure(_ error: Error) -> FlutterError {
        FlutterError(code: "JPC_METAL", message: String(describing: error), details: nil)
    }
}

private final class MetalContext {
    let device: MTLDevice
    let pipeline: MTLRenderPipelineState
    let white: MTLTexture
    let quadIndices: MTLBuffer
    static let maxQuads = 682

    init() throws {
        guard let device = MTLCreateSystemDefaultDevice() else {
            throw JpcError.invalid("Metal unavailable")
        }
        self.device = device
        var indices = [UInt16]()
        indices.reserveCapacity(Self.maxQuads * 6)
        for i in 0..<Self.maxQuads {
            let v = UInt16(i * 4)
            indices.append(contentsOf: [v, v + 1, v + 2, v + 2, v + 1, v + 3])
        }
        guard let indexBuffer = indices.withUnsafeBytes({ bytes in
            device.makeBuffer(bytes: bytes.baseAddress!, length: bytes.count, options: .storageModeShared)
        }) else { throw JpcError.invalid("Quad index buffer unavailable") }
        quadIndices = indexBuffer
        let source = """
        #include <metal_stdlib>
        using namespace metal;
        struct Varying { float4 position [[position]]; float2 uv; };
        vertex Varying jpc_vertex(uint id [[vertex_id]], constant float4 *vertices [[buffer(0)]]) {
            float4 v = vertices[id];
            return {float4(v.xy, 0.0, 1.0), v.zw};
        }
        fragment float4 jpc_fragment(Varying in [[stage_in]],
                                    texture2d<float> image [[texture(0)]],
                                    constant float4 &tint [[buffer(0)]]) {
            constexpr sampler nearest(coord::normalized, address::clamp_to_edge, filter::nearest);
            return image.sample(nearest, in.uv) * tint;
        }
        """
        let library = try device.makeLibrary(source: source, options: nil)
        let descriptor = MTLRenderPipelineDescriptor()
        descriptor.vertexFunction = library.makeFunction(name: "jpc_vertex")
        descriptor.fragmentFunction = library.makeFunction(name: "jpc_fragment")
        let color = descriptor.colorAttachments[0]!
        color.pixelFormat = .bgra8Unorm
        color.isBlendingEnabled = true
        color.sourceRGBBlendFactor = .sourceAlpha
        color.destinationRGBBlendFactor = .oneMinusSourceAlpha
        color.sourceAlphaBlendFactor = .one
        color.destinationAlphaBlendFactor = .oneMinusSourceAlpha
        pipeline = try device.makeRenderPipelineState(descriptor: descriptor)
        let desc = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba8Unorm,
                                                           width: 1, height: 1, mipmapped: false)
        desc.storageMode = .shared
        desc.usage = .shaderRead
        guard let texture = device.makeTexture(descriptor: desc) else {
            throw JpcError.invalid("Metal texture unavailable")
        }
        var rgba: UInt32 = 0xffffffff
        withUnsafeBytes(of: &rgba) {
            texture.replace(region: MTLRegionMake2D(0, 0, 1, 1), mipmapLevel: 0,
                            withBytes: $0.baseAddress!, bytesPerRow: 4)
        }
        white = texture
    }

    func uploaded(_ data: Data, offset: Int, width: Int, height: Int,
                  reusing existing: MTLTexture? = nil) throws -> MTLTexture {
        try validateSize(width, height)
        guard offset >= 0, offset <= data.count, width * height * 4 <= data.count - offset else {
            throw JpcError.invalid("Resource truncated")
        }
        let texture: MTLTexture
        if let existing = existing {
            texture = existing
        } else {
            let descriptor = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba8Unorm,
                                                                       width: width, height: height, mipmapped: false)
            descriptor.storageMode = .shared
            descriptor.usage = .shaderRead
            guard let allocated = device.makeTexture(descriptor: descriptor) else {
                throw JpcError.invalid("Resource allocation failed")
            }
            texture = allocated
        }
        data.withUnsafeBytes { bytes in
            texture.replace(region: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0,
                            withBytes: bytes.baseAddress!.advanced(by: offset), bytesPerRow: width * 4)
        }
        return texture
    }
}

private func validateSize(_ w: Int, _ h: Int) throws {
    guard w > 0, h > 0, w <= 8192, h <= 8192, w * h <= 16_777_216 else {
        throw JpcError.invalid("Invalid texture size")
    }
}

private struct Reader {
    let bytes: UnsafePointer<UInt8>
    let count: Int
    var offset = 0
    mutating func take(_ n: Int) throws -> Int {
        guard n >= 0, n <= count - offset else { throw JpcError.invalid("Truncated JPC1") }
        let start = offset
        offset += n
        return start
    }
    func u8(_ p: Int) -> Int { Int(bytes[p]) }
    func u16(_ p: Int) -> Int { (u8(p) << 8) | u8(p + 1) }
    func i16(_ p: Int) -> Int { Int(Int16(bitPattern: UInt16(u16(p)))) }
    func u32(_ p: Int) -> UInt32 { (UInt32(u16(p)) << 16) | UInt32(u16(p + 2)) }
    func i32(_ p: Int) -> Int { Int(Int32(bitPattern: u32(p))) }
}

private struct Clip: Equatable {
    let l: Int, t: Int, r: Int, b: Int
    var empty: Bool { r <= l || b <= t }
}

private struct TextSprite {
    let texture: MTLTexture
    let baseline: Int
    var bytes: Int { texture.width * texture.height * 4 }
}

private struct CachedSprite {
    let sprite: TextSprite
    var lastUsed: UInt64
}

private final class MetalSession {
    let texture = JpcTexture()
    let worker = DispatchQueue(label: "jp.jpc.render", qos: .userInitiated)
    let context: MetalContext
    let queue: MTLCommandQueue
    private let decoder = JpcStreamDecoder()
    private var frameDirty = false
    private var lastRepeatableFrame: Data?
    private let vertexStorage = VertexStorage()
    private var cache: CVMetalTextureCache?
    private var pixelPool: CVPixelBufferPool?
    private var screen: MTLTexture?
    private var scratch: MTLTexture?
    private var resources: [Int: MTLTexture] = [:]
    private var availableUploads: [MTLTexture] = []
    private var submittedUploads: [MTLTexture] = []
    private var pooledUploadBytes = 0
    private var sprites: [String: CachedSprite] = [:]
    private var spriteClock: UInt64 = 0
    private var spriteBytes = 0

    init(_ context: MetalContext) throws {
        self.context = context
        guard let queue = context.device.makeCommandQueue() else {
            throw JpcError.invalid("Metal command queue unavailable")
        }
        self.queue = queue
        guard CVMetalTextureCacheCreate(kCFAllocatorDefault, nil, context.device, nil, &cache) == kCVReturnSuccess else {
            throw JpcError.invalid("CVMetalTextureCache unavailable")
        }
    }

    private func target(_ w: Int, _ h: Int) throws -> (MTLTexture, Bool) {
        if let screen = screen, screen.width == w, screen.height == h { return (screen, false) }
        try validateSize(w, h)
        let desc = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .bgra8Unorm,
                                                           width: w, height: h, mipmapped: false)
        desc.storageMode = .private
        desc.usage = [.renderTarget, .shaderRead]
        guard let target = context.device.makeTexture(descriptor: desc) else {
            throw JpcError.invalid("Framebuffer allocation failed")
        }
        let attributes: [String: Any] = [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: w,
            kCVPixelBufferHeightKey as String: h,
            kCVPixelBufferMetalCompatibilityKey as String: true,
            kCVPixelBufferIOSurfacePropertiesKey as String: [:]
        ]
        var pool: CVPixelBufferPool?
        guard CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attributes as CFDictionary, &pool) == kCVReturnSuccess,
              let pixelPool = pool else { throw JpcError.invalid("Pixel buffer pool unavailable") }
        self.pixelPool = pixelPool
        if let cache = cache { CVMetalTextureCacheFlush(cache, 0) }
        screen = target
        scratch = nil
        pooledUploadBytes -= availableUploads.reduce(0) { $0 + $1.width * $1.height * 4 }
        availableUploads.removeAll(keepingCapacity: true)
        return (target, true)
    }

    private func copyToPixel(_ batch: DrawBatch) throws -> (CVPixelBuffer, CVMetalTexture) {
        guard let pool = pixelPool, let cache = cache else { throw JpcError.invalid("Pixel pool missing") }
        var buffer: CVPixelBuffer?
        // Giới hạn số buffer đang sống, kể cả buffer raster thread còn giữ.
        // Không ghi đè ảnh Flutter đang đọc khi GPU/raster chậm hơn viewer.
        let limits = [kCVPixelBufferPoolAllocationThresholdKey as String: 6] as CFDictionary
        var allocation = CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(kCFAllocatorDefault, pool, limits, &buffer)
        if allocation == kCVReturnWouldExceedAllocationThreshold {
            CVMetalTextureCacheFlush(cache, 0)
            allocation = CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(kCFAllocatorDefault, pool, limits, &buffer)
        }
        guard allocation == kCVReturnSuccess, let pixel = buffer else {
            throw JpcError.invalid("Pixel buffer allocation failed: \(allocation)")
        }
        var wrapper: CVMetalTexture?
        let status = CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault, cache, pixel, nil,
                                                               .bgra8Unorm, batch.w, batch.h, 0, &wrapper)
        guard status == kCVReturnSuccess, let image = wrapper, let destination = CVMetalTextureGetTexture(image) else {
            throw JpcError.invalid("Pixel buffer texture unavailable")
        }
        try batch.copy(batch.target, x: 0, y: 0, width: batch.w, height: batch.h,
                       to: destination, dx: 0, dy: 0)
        return (pixel, image)
    }

    private func copyArea(_ batch: DrawBatch, _ sx: Int, _ sy: Int, _ w: Int, _ h: Int,
                          _ dx: Int, _ dy: Int) throws {
        let l = max(0, -sx, batch.clip.l - dx), t = max(0, -sy, batch.clip.t - dy)
        let r = min(w, batch.w - sx, batch.clip.r - dx), b = min(h, batch.h - sy, batch.clip.b - dy)
        guard l < r, t < b else { return }
        let cw = r - l, ch = b - t
        if scratch == nil || scratch!.width < cw || scratch!.height < ch {
            let desc = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .bgra8Unorm,
                                                               width: cw, height: ch, mipmapped: false)
            desc.storageMode = .private
            desc.usage = .shaderRead
            scratch = context.device.makeTexture(descriptor: desc)
        }
        guard let temp = scratch else { throw JpcError.invalid("copyArea allocation failed") }
        try batch.copy(batch.target, x: sx + l, y: sy + t, width: cw, height: ch, to: temp, dx: 0, dy: 0)
        try batch.image(temp, sx: 0, sy: 0, width: cw, height: ch, transform: 0, dx: dx + l, dy: dy + t)
    }

    private func sprite(_ text: String, _ face: Int, _ style: Int, _ size: Int) throws -> TextSprite {
        let key = "\(face)|\(style)|\(size)|\(text)"
        spriteClock += 1
        if var cached = sprites[key] {
            cached.lastUsed = spriteClock
            sprites[key] = cached
            return cached.sprite
        }
        let base = face == 32 ? (UIFont(name: "Courier", size: CGFloat(size)) ?? UIFont.systemFont(ofSize: CGFloat(size)))
                              : UIFont.systemFont(ofSize: CGFloat(size))
        var traits: UIFontDescriptor.SymbolicTraits = []
        if style & 1 != 0 { traits.insert(.traitBold) }
        if style & 2 != 0 { traits.insert(.traitItalic) }
        let font = base.fontDescriptor.withSymbolicTraits(traits).map { UIFont(descriptor: $0, size: CGFloat(size)) } ?? base
        let string = NSAttributedString(string: text, attributes: [
            .font: font, .foregroundColor: UIColor.white
        ])
        let line = CTLineCreateWithAttributedString(string as CFAttributedString)
        var ascent: CGFloat = 0, descent: CGFloat = 0, leading: CGFloat = 0
        let advance = CTLineGetTypographicBounds(line, &ascent, &descent, &leading)
        let w = max(1, Int(ceil(advance)) + 4)
        let h = max(1, Int(ceil(ascent + descent)) + 4)
        let baseline = 2 + Int(ascent.rounded())
        try validateSize(w, h)
        var rgba = Data(count: w * h * 4)
        let ok = rgba.withUnsafeMutableBytes { (bytes: UnsafeMutableRawBufferPointer) -> Bool in
            guard let cg = CGContext(data: bytes.baseAddress, width: w, height: h, bitsPerComponent: 8,
                                     bytesPerRow: w * 4, space: CGColorSpaceCreateDeviceRGB(),
                                     bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue) else { return false }
            cg.textPosition = CGPoint(x: 2, y: h - baseline)
            CTLineDraw(line, cg)
            // Texture dùng alpha thẳng; màu chữ được áp bằng tint tại GPU.
            let pixels = bytes.bindMemory(to: UInt8.self)
            for p in stride(from: 0, to: pixels.count, by: 4) {
                pixels[p] = 255; pixels[p + 1] = 255; pixels[p + 2] = 255
            }
            return true
        }
        guard ok else { throw JpcError.invalid("Text rasterization failed") }
        let sprite = TextSprite(texture: try context.uploaded(rgba, offset: 0, width: w, height: h), baseline: baseline)
        let limit = 4 * 1024 * 1024
        if sprite.bytes <= limit {
            while sprites.count >= 600 || spriteBytes + sprite.bytes > limit {
                guard let oldest = sprites.min(by: { $0.value.lastUsed < $1.value.lastUsed }) else { break }
                spriteBytes -= oldest.value.sprite.bytes
                sprites.removeValue(forKey: oldest.key)
            }
            sprites[key] = CachedSprite(sprite: sprite, lastUsed: spriteClock)
            spriteBytes += sprite.bytes
        }
        return sprite
    }

    private func transientUpload(_ data: Data, offset: Int, width: Int, height: Int) throws -> MTLTexture {
        let index = availableUploads.firstIndex { $0.width == width && $0.height == height }
        let existing = index.map { availableUploads[$0] }
        let image = try context.uploaded(data, offset: offset, width: width, height: height, reusing: existing)
        if let index = index {
            availableUploads.remove(at: index)
            submittedUploads.append(image)
        } else {
            let bytes = width * height * 4
            if availableUploads.count + submittedUploads.count < 8 && pooledUploadBytes + bytes <= 2 * 1024 * 1024 {
                pooledUploadBytes += bytes
                submittedUploads.append(image)
            }
        }
        return image
    }

    typealias Frame = (width: Int, height: Int, pixel: CVPixelBuffer?)
    private typealias EncodedFrame = (width: Int, height: Int, output: (CVPixelBuffer, CVMetalTexture)?)

    func render(_ packets: [[Any]], present: Bool,
                completion: @escaping (Result<Frame, Error>) -> Void) throws {
        // The caller submits one batch at a time, after GPU completion.
        vertexStorage.reset()
        availableUploads.append(contentsOf: submittedUploads)
        submittedUploads.removeAll(keepingCapacity: true)
        let submission = MetalSubmission(queue)
        var frame: EncodedFrame = (0, 0, nil)
        for (index, packet) in packets.enumerated() {
            guard packet.count == 2, let data = packet[0] as? FlutterStandardTypedData,
                  let discard = packet[1] as? Bool else {
                throw JpcError.invalid("Invalid JPC1 packet")
            }
            frame = try autoreleasepool {
                try renderPacket(data.data, discard: discard,
                                 present: present && index == packets.count - 1,
                                 submission: submission)
            }
        }
        let output = frame
        guard let command = submission.command else {
            completion(.success((output.width, output.height, nil)))
            return
        }
        command.addCompletedHandler { completed in
            // Keep the CVMetalTexture alive through the GPU blit.
            withExtendedLifetime(output.output) {
                if completed.status == .completed {
                    completion(.success((output.width, output.height, output.output?.0)))
                } else {
                    completion(.failure(completed.error ?? JpcError.invalid("Metal command failed")))
                }
            }
        }
        command.commit()
    }

    private func renderPacket(_ wire: Data, discard: Bool, present: Bool,
                              submission: MetalSubmission) throws -> EncodedFrame {
        guard let data = decoder.decodeBorrowed(wire) else {
            throw JpcError.invalid("JPC1 deflate stream")
        }
        return try data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            guard let bytes = raw.bindMemory(to: UInt8.self).baseAddress else {
                throw JpcError.invalid("Empty JPC1 frame")
            }
            return try renderDecoded(data, bytes: bytes, discard: discard, present: present, submission: submission)
        }
    }

    private func renderDecoded(_ data: Data, bytes: UnsafePointer<UInt8>, discard: Bool,
                               present: Bool, submission: MetalSubmission) throws -> EncodedFrame {
        var input = Reader(bytes: bytes, count: data.count)
        _ = try input.take(10)
        let version = input.u8(4), flags = input.u8(5)
        guard input.u32(0) == 0x4a504331, (version == 3 || version == 4), flags & 6 == 0 else {
            throw JpcError.invalid("JPC1 header")
        }
        if version == 4 { _ = try input.take(16) }
        let key = flags & 1 != 0
        let w = input.u16(6), h = input.u16(8)
        // Before the first keyframe, only advance the inflater.
        if discard { return (w, h, nil) }
        let (target, clear) = try self.target(w, h)
        let repeated = !clear && (lastRepeatableFrame.map { JpcSameDrawing($0, data) } ?? false)
        if repeated && (!frameDirty || !present) { return (w, h, nil) }
        let batch = DrawBatch(context: context, submission: submission, target: target, clear: clear, storage: vertexStorage)
        defer { batch.abort() }
        // A repeated opaque redraw needs only the pending presentation, if any.
        if repeated { return try complete(batch, present: present) }
        var resourcesChanged = key
        var repeatable = !key && data.count <= 256 * 1024
        var firstDraw = true
        if key { resources.removeAll(keepingCapacity: true) }
        while input.offset < data.count {
            let opcodeOffset = try input.take(1)
            let op = input.u8(opcodeOffset)
            // Replaying alpha blends, screen reads or resource mutations is not
            // necessarily idempotent. Only cache a complete opaque redraw.
            if op == 2 || op == 3 || op == 4 {
                resourcesChanged = true
                repeatable = false
            }
            if op == 15 { repeatable = false }
            if op >= 10 && firstDraw && op != 10 {
                firstDraw = false
                repeatable = false
            }
            switch op {
            case 1:
                let p = try input.take(13)
                let rgb = input.u32(p)
                batch.color = SIMD4(Float((rgb >> 16) & 255) / 255,
                                    Float((rgb >> 8) & 255) / 255, Float(rgb & 255) / 255, 1)
                batch.clip = Clip(l: max(0, input.i16(p + 4)), t: max(0, input.i16(p + 6)),
                                  r: min(w, input.i16(p + 8)), b: min(h, input.i16(p + 10)))
                batch.stroke = input.u8(p + 12)
            case 2:
                let p = try input.take(20)
                let rw = input.u16(p + 12), rh = input.u16(p + 14), n = input.i32(p + 16)
                let start = try input.take(n)
                guard n == rw * rh * 4 else { throw JpcError.invalid("Resource size mismatch") }
                resources[input.i32(p)] = try context.uploaded(data, offset: start, width: rw, height: rh)
            case 3:
                let p = try input.take(4)
                resources.removeValue(forKey: input.i32(p))
            case 4:
                let p = try input.take(24)
                let x = input.u16(p + 12), y = input.u16(p + 14), pw = input.u16(p + 16), ph = input.u16(p + 18)
                let n = input.i32(p + 20), start = try input.take(n)
                guard let resource = resources[input.i32(p)], pw > 0, ph > 0, n == pw * ph * 4,
                      x + pw <= resource.width, y + ph <= resource.height else {
                    throw JpcError.invalid("Resource patch bounds")
                }
                let patch = try transientUpload(data, offset: start, width: pw, height: ph)
                try batch.copy(patch, x: 0, y: 0, width: pw, height: ph, to: resource, dx: x, dy: y)
            case 10, 11, 12:
                let p = try input.take(8)
                let a = input.i16(p), b = input.i16(p + 2), c = input.i16(p + 4), d = input.i16(p + 6)
                if firstDraw {
                    firstDraw = false
                    repeatable = repeatable && batch.coversScreen(a, b, c, d)
                }
                if op == 10 { try batch.fill(a, b, c, d) }
                else if op == 11 { try batch.line(a, b, c, d) }
                else { try batch.rect(a, b, c, d) }
            case 13:
                let p = try input.take(17)
                guard let resource = resources[input.i32(p)] else { throw JpcError.invalid("Missing image") }
                try batch.image(resource, sx: input.i16(p + 4), sy: input.i16(p + 6),
                                width: input.i16(p + 8), height: input.i16(p + 10), transform: input.u8(p + 12),
                                dx: input.i16(p + 13), dy: input.i16(p + 15))
            case 14:
                let p = try input.take(12)
                let rw = input.i16(p + 4), rh = input.i16(p + 6), n = input.i32(p + 8)
                let start = try input.take(n)
                guard rw > 0, rh > 0, n == rw * rh * 4 else { throw JpcError.invalid("RGB size mismatch") }
                if !batch.clip.empty {
                    try validateSize(rw, rh)
                    let x = input.i16(p), y = input.i16(p + 2)
                    if x >= batch.clip.r || y >= batch.clip.b || x + rw <= batch.clip.l || y + rh <= batch.clip.t { continue }
                    let resource = try transientUpload(data, offset: start, width: rw, height: rh)
                    try batch.image(resource, sx: 0, sy: 0, width: rw, height: rh, transform: 0,
                                    dx: x, dy: y)
                }
            case 15:
                let p = try input.take(12)
                try copyArea(batch, input.i16(p), input.i16(p + 2), input.i16(p + 4), input.i16(p + 6),
                                       input.i16(p + 8), input.i16(p + 10))
            case 16:
                let p = try input.take(12)
                try batch.triangle(input.i16(p), input.i16(p + 2), input.i16(p + 4),
                                             input.i16(p + 6), input.i16(p + 8), input.i16(p + 10))
            case 17:
                let p = try input.take(17)
                try batch.arc(input.i16(p), input.i16(p + 2), input.i16(p + 4), input.i16(p + 6),
                                        input.i32(p + 8), input.i32(p + 12), input.u8(p + 16) != 0)
            case 18:
                let p = try input.take(13)
                try batch.roundRect(input.i16(p), input.i16(p + 2), input.i16(p + 4), input.i16(p + 6),
                                              input.i16(p + 8), input.i16(p + 10), input.u8(p + 12) != 0)
            case 19:
                let p = try input.take(11), n = input.i32(p + 7), start = try input.take(n)
                if n > 0 && !batch.clip.empty {
                    let text = String(decoding: data[start..<(start + n)], as: UTF8.self)
                    let style = input.u8(p + 5)
                    let sp = try sprite(text, input.u8(p + 4), style, max(1, input.u8(p + 6)))
                    let x = input.i16(p), y = input.i16(p + 2)
                    try batch.image(sp.texture, sx: 0, sy: 0, width: sp.texture.width, height: sp.texture.height,
                                    transform: 0, dx: x - 2, dy: y - sp.baseline, tint: batch.color)
                    if style & 4 != 0 { try batch.fill(x, y + 1, sp.texture.width - 4, 1) }
                }
            default:
                throw JpcError.invalid("Unsupported JPC1 opcode \(op)")
            }
        }
        let result = try complete(batch, present: present)
        if repeatable && !firstDraw {
            lastRepeatableFrame = Data(bytes: bytes, count: data.count)
        } else if batch.hasScreenWrites || resourcesChanged {
            lastRepeatableFrame = nil
        }
        return result
    }

    private func complete(_ batch: DrawBatch, present: Bool) throws -> EncodedFrame {
        try batch.finish()
        frameDirty = frameDirty || batch.hasScreenWrites
        let output = present && frameDirty ? try copyToPixel(batch) : nil
        if output != nil { frameDirty = false }
        return (batch.w, batch.h, output)
    }
}

// Reuse CPU vertices and a bounded set of GPU buffers after the previous
// command buffer has completed. Extra batches still allocate transiently.
private final class VertexStorage {
    var pending: [SIMD4<Float>] = []
    private var buffers: [MTLBuffer] = []
    private var used = 0
    private let capacity = 64 * 1024

    init() { pending.reserveCapacity(1024) }

    func reset() {
        pending.removeAll(keepingCapacity: true)
        used = 0
    }

    func upload(_ bytes: UnsafeRawBufferPointer, device: MTLDevice) throws -> MTLBuffer {
        if used < 4 && bytes.count <= capacity {
            if used == buffers.count {
                guard let buffer = device.makeBuffer(length: capacity, options: .storageModeShared) else {
                    throw JpcError.invalid("Vertex buffer allocation failed")
                }
                buffers.append(buffer)
            }
            let buffer = buffers[used]
            used += 1
            buffer.contents().copyMemory(from: bytes.baseAddress!, byteCount: bytes.count)
            return buffer
        }
        guard let buffer = device.makeBuffer(bytes: bytes.baseAddress!, length: bytes.count, options: .storageModeShared) else {
            throw JpcError.invalid("Vertex buffer allocation failed")
        }
        return buffer
    }
}

private final class MetalSubmission {
    private let queue: MTLCommandQueue
    private(set) var command: MTLCommandBuffer?

    init(_ queue: MTLCommandQueue) {
        self.queue = queue
    }

    func commandBuffer() throws -> MTLCommandBuffer {
        if let command = command { return command }
        guard let buffer = queue.makeCommandBuffer() else { throw JpcError.invalid("Metal command buffer unavailable") }
        command = buffer
        return buffer
    }

}
// Một render pass cho các lệnh vẽ liên tiếp. Các quad liên tiếp cùng texture,
// clip và màu được gộp để hạn chế số draw call. Chỉ ngắt pass khi copy/patch.
private final class DrawBatch {
    let context: MetalContext
    private let submission: MetalSubmission
    let target: MTLTexture
    var w: Int { target.width }
    var h: Int { target.height }
    var color = SIMD4<Float>(0, 0, 0, 1)
    var clip: Clip
    var stroke = 0
    private var clear: Bool
    private var clearColor = MTLClearColorMake(0, 0, 0, 1)
    private(set) var hasScreenWrites = false
    private var encoder: MTLRenderCommandEncoder?
    private let storage: VertexStorage
    private var pendingTexture: MTLTexture?
    private var pendingClip: Clip?
    private var pendingTint = SIMD4<Float>(repeating: 1)
    private var encodedTexture: MTLTexture?
    private var encodedClip: Clip?
    private var encodedTint: SIMD4<Float>?

    init(context: MetalContext, submission: MetalSubmission, target: MTLTexture, clear: Bool, storage: VertexStorage) {
        self.context = context
        self.submission = submission
        self.target = target
        self.clear = clear
        self.storage = storage
        clip = Clip(l: 0, t: 0, r: target.width, b: target.height)
    }

    private func begin() throws -> MTLRenderCommandEncoder {
        if let encoder = encoder { return encoder }
        let pass = MTLRenderPassDescriptor()
        let attachment = pass.colorAttachments[0]!
        attachment.texture = target
        attachment.loadAction = clear ? .clear : .load
        attachment.clearColor = clearColor
        attachment.storeAction = .store
        guard let e = try submission.commandBuffer().makeRenderCommandEncoder(descriptor: pass) else {
            throw JpcError.invalid("Metal render encoder unavailable")
        }
        e.setRenderPipelineState(context.pipeline)
        e.setViewport(MTLViewport(originX: 0, originY: 0, width: Double(w), height: Double(h), znear: 0, zfar: 1))
        encoder = e
        encodedTexture = nil
        encodedClip = nil
        encodedTint = nil
        hasScreenWrites = true
        clear = false
        return e
    }

    private func flush() throws {
        guard !storage.pending.isEmpty, let texture = pendingTexture, let c = pendingClip else { return }
        let e = try begin()
        if encodedClip != c {
            e.setScissorRect(MTLScissorRect(x: c.l, y: c.t, width: c.r - c.l, height: c.b - c.t))
            encodedClip = c
        }
        if encodedTexture !== texture {
            e.setFragmentTexture(texture, index: 0)
            encodedTexture = texture
        }
        if encodedTint != pendingTint {
            var tint = pendingTint
            e.setFragmentBytes(&tint, length: MemoryLayout<SIMD4<Float>>.stride, index: 0)
            encodedTint = tint
        }
        let n = storage.pending.count
        try storage.pending.withUnsafeBytes { bytes in
            if bytes.count <= 4096 {
                e.setVertexBytes(bytes.baseAddress!, length: bytes.count, index: 0)
            } else {
                let buffer = try storage.upload(bytes, device: context.device)
                e.setVertexBuffer(buffer, offset: 0, index: 0)
            }
        }
        e.drawIndexedPrimitives(type: .triangle, indexCount: n / 4 * 6,
                                indexType: .uint16, indexBuffer: context.quadIndices, indexBufferOffset: 0)
        storage.pending.removeAll(keepingCapacity: true)
        pendingTexture = nil
    }

    func finish() throws {
        try flush()
        if clear { _ = try begin() }
        encoder?.endEncoding()
        encoder = nil
    }

    func abort() {
        encoder?.endEncoding()
        encoder = nil
        storage.pending.removeAll(keepingCapacity: true)
    }

    func copy(_ from: MTLTexture, x: Int, y: Int, width: Int, height: Int,
              to: MTLTexture, dx: Int, dy: Int) throws {
        try finish()
        guard let blit = try submission.commandBuffer().makeBlitCommandEncoder() else { throw JpcError.invalid("Metal blit unavailable") }
        blit.copy(from: from, sourceSlice: 0, sourceLevel: 0,
                  sourceOrigin: MTLOrigin(x: x, y: y, z: 0),
                  sourceSize: MTLSize(width: width, height: height, depth: 1),
                  to: to, destinationSlice: 0, destinationLevel: 0,
                  destinationOrigin: MTLOrigin(x: dx, y: dy, z: 0))
        blit.endEncoding()
    }

    private func vertex(_ x: Int, _ y: Int, _ u: Float, _ v: Float) -> SIMD4<Float> {
        SIMD4(2 * Float(x) / Float(w) - 1, 1 - 2 * Float(y) / Float(h), u, v)
    }

    private func quad(_ texture: MTLTexture, _ tint: SIMD4<Float>,
                      _ a: SIMD4<Float>, _ b: SIMD4<Float>, _ c: SIMD4<Float>, _ d: SIMD4<Float>) throws {
        guard !clip.empty else { return }
        if pendingTexture !== texture || pendingClip != clip || pendingTint != tint ||
            storage.pending.count >= MetalContext.maxQuads * 4 {
            try flush()
            pendingTexture = texture
            pendingClip = clip
            pendingTint = tint
        }
        storage.pending.append(a)
        storage.pending.append(b)
        storage.pending.append(c)
        storage.pending.append(d)
    }

    func image(_ texture: MTLTexture, sx: Int, sy: Int, width: Int, height: Int,
               transform: Int, dx: Int, dy: Int, tint: SIMD4<Float> = SIMD4(repeating: 1)) throws {
        guard width > 0, height > 0, !clip.empty else { return }
        guard (0...7).contains(transform) else { throw JpcError.invalid("Image transform") }
        let l = max(0, -sx), t = max(0, -sy)
        let r = min(width, texture.width - sx), b = min(height, texture.height - sy)
        guard l < r, t < b else { return }
        let destW = transform >= 4 ? height : width, destH = transform >= 4 ? width : height
        guard dx < clip.r, dy < clip.b, dx + destW > clip.l, dy + destH > clip.t else { return }
        func corner(_ i: Int, _ j: Int) -> SIMD4<Float> {
            let x: Int, y: Int
            switch transform {
            case 1: (x, y) = (i, height - j)
            case 2: (x, y) = (width - i, j)
            case 3: (x, y) = (width - i, height - j)
            case 4: (x, y) = (j, i)
            case 5: (x, y) = (height - j, i)
            case 6: (x, y) = (j, width - i)
            case 7: (x, y) = (height - j, width - i)
            default: (x, y) = (i, j)
            }
            return vertex(dx + x, dy + y, Float(sx + i) / Float(texture.width), Float(sy + j) / Float(texture.height))
        }
        try quad(texture, tint, corner(l, t), corner(r, t), corner(l, b), corner(r, b))
    }

    func coversScreen(_ x: Int, _ y: Int, _ width: Int, _ height: Int) -> Bool {
        clip.l == 0 && clip.t == 0 && clip.r == w && clip.b == h &&
        min(x, x + width) <= 0 && max(x, x + width) >= w &&
        min(y, y + height) <= 0 && max(y, y + height) >= h
    }

    func fill(_ x: Int, _ y: Int, _ width: Int, _ height: Int) throws {
        let l = max(clip.l, min(x, x + width)), r = min(clip.r, max(x, x + width))
        let t = max(clip.t, min(y, y + height)), b = min(clip.b, max(y, y + height))
        guard l < r, t < b else { return }
        if !hasScreenWrites && storage.pending.isEmpty && l == 0 && t == 0 && r == w && b == h {
            clear = true
            clearColor = MTLClearColorMake(Double(color.x), Double(color.y), Double(color.z), 1)
            return
        }
        try quad(context.white, color, vertex(l, t, 0, 0), vertex(r, t, 1, 0),
                 vertex(l, b, 0, 1), vertex(r, b, 1, 1))
    }

    func line(_ ax: Int, _ ay: Int, _ bx: Int, _ by: Int) throws {
        guard !clip.empty, max(ax, bx) >= clip.l, min(ax, bx) < clip.r,
              max(ay, by) >= clip.t, min(ay, by) < clip.b else { return }
        if stroke == 0 && ay == by { try fill(min(ax, bx), ay, abs(bx - ax) + 1, 1); return }
        if stroke == 0 && ax == bx { try fill(ax, min(ay, by), 1, abs(by - ay) + 1); return }
        var x = ax, y = ay, step = 0
        let dx = abs(bx - ax), sx = ax < bx ? 1 : -1
        let dy = -abs(by - ay), sy = ay < by ? 1 : -1
        var err = dx + dy
        while true {
            if stroke == 0 || step & 1 == 0 { try fill(x, y, 1, 1) }
            if x == bx && y == by { break }
            let e2 = err * 2
            if e2 >= dy { err += dy; x += sx }
            if e2 <= dx { err += dx; y += sy }
            step += 1
        }
    }

    func rect(_ x: Int, _ y: Int, _ width: Int, _ height: Int) throws {
        try line(x, y, x + width, y)
        try line(x + width, y, x + width, y + height)
        try line(x + width, y + height, x, y + height)
        try line(x, y + height, x, y)
    }

    func triangle(_ x1: Int, _ y1: Int, _ x2: Int, _ y2: Int, _ x3: Int, _ y3: Int) throws {
        func edge(_ ax: Int, _ ay: Int, _ bx: Int, _ by: Int, _ px: Int, _ py: Int) -> Int {
            (px - ax) * (by - ay) - (py - ay) * (bx - ax)
        }
        let area = edge(x1, y1, x2, y2, x3, y3)
        if area == 0 {
            try line(x1, y1, x2, y2); try line(x2, y2, x3, y3); return
        }
        let l = max(clip.l, min(x1, x2, x3)), r = min(clip.r - 1, max(x1, x2, x3))
        let t = max(clip.t, min(y1, y2, y3)), b = min(clip.b - 1, max(y1, y2, y3))
        guard l <= r, t <= b else { return }
        // Intersect the three inclusive integer half-planes per scanline.
        // This preserves the original edge tests without scanning every pixel.
        let sign = area > 0 ? 1 : -1
        let edges = [
            (sign * (y2 - y1), sign * (x2 - x1), sign * edge(x1, y1, x2, y2, l, t)),
            (sign * (y3 - y2), sign * (x3 - x2), sign * edge(x2, y2, x3, y3, l, t)),
            (sign * (y1 - y3), sign * (x1 - x3), sign * edge(x3, y3, x1, y1, l, t))
        ]
        for y in t...b {
            var left = 0, right = r - l
            for (slope, dy, initial) in edges {
                let value = initial - dy * (y - t)
                if slope > 0 {
                    if value < 0 { left = max(left, (-value + slope - 1) / slope) }
                } else if value < 0 {
                    right = -1
                    break
                } else if slope < 0 {
                    right = min(right, value / -slope)
                }
            }
            if left <= right { try fill(l + left, y, right - left + 1, 1) }
        }
    }

    func arc(_ x: Int, _ y: Int, _ width: Int, _ height: Int, _ start: Int, _ angle: Int, _ filled: Bool) throws {
        guard width >= 0, height >= 0, angle != 0, !clip.empty,
              x + width + 2 > clip.l, y + height + 2 > clip.t, x - 1 < clip.r, y - 1 < clip.b else { return }
        let rx = Double(width) / 2, ry = Double(height) / 2
        if filled {
            guard rx > 0, ry > 0 else { return }
            let cx = Double(x) + rx, cy = Double(y) + ry
            let full = abs(angle) >= 360
            let a0 = Double(((angle < 0 ? start + angle : start) % 360 + 360) % 360)
            let span = Double(min(360, abs(angle)))
            let top = max(clip.t, y), bottom = min(clip.b, y + height)
            guard top < bottom else { return }
            for row in top..<bottom {
                let dy = (Double(row) + 0.5 - cy) / ry
                if dy <= -1 || dy >= 1 { continue }
                let half = rx * sqrt(1 - dy * dy)
                let left = max(clip.l, Int(ceil(cx - half - 0.5)))
                let right = min(clip.r - 1, Int(floor(cx + half - 0.5)))
                guard left <= right else { continue }
                if full { try fill(left, row, right - left + 1, 1); continue }
                var run: Int?
                for col in left...right {
                    var deg = atan2(cy - Double(row) - 0.5, Double(col) + 0.5 - cx) * 180 / .pi
                    if deg < 0 { deg += 360 }
                    let rel = (deg - a0 + 360).truncatingRemainder(dividingBy: 360)
                    if rel <= span {
                        if run == nil { run = col }
                    } else if let first = run {
                        try fill(first, row, col - first, 1); run = nil
                    }
                }
                if let first = run { try fill(first, row, right - first + 1, 1) }
            }
            return
        }
        // MIDP cung từ 360 độ trở lên là một đường tròn đầy đủ.
        let sweep = max(-360, min(360, angle))
        let steps = max(12, abs(sweep) * max(width, height) / 90)
        let initial = -Double(start % 360) * .pi / 180, delta = -Double(sweep) * .pi / 180 / Double(steps)
        let cx = x + width / 2, cy = y + height / 2
        func point(_ a: Double) -> (Int, Int) {
            (cx + Int(floor(cos(a) * rx + 0.5)), cy + Int(floor(sin(a) * ry + 0.5)))
        }
        var last = point(initial)
        for i in 1...steps {
            let next = point(initial + delta * Double(i))
            try line(last.0, last.1, next.0, next.1)
            last = next
        }
    }

    func roundRect(_ x: Int, _ y: Int, _ w: Int, _ h: Int, _ arcW: Int, _ arcH: Int, _ filled: Bool) throws {
        let aw = max(0, min(w, arcW)), ah = max(0, min(h, arcH))
        if filled {
            try fill(x + aw / 2, y, w - aw, h + 1)
            try fill(x, y + ah / 2, w + 1, h - ah)
        } else {
            try line(x + aw / 2, y, x + w - aw / 2, y)
            try line(x + aw / 2, y + h, x + w - aw / 2, y + h)
            try line(x, y + ah / 2, x, y + h - ah / 2)
            try line(x + w, y + ah / 2, x + w, y + h - ah / 2)
        }
        try arc(x, y, aw, ah, 90, 90, filled)
        try arc(x + w - aw, y, aw, ah, 0, 90, filled)
        try arc(x, y + h - ah, aw, ah, 180, 90, filled)
        try arc(x + w - aw, y + h - ah, aw, ah, 270, 90, filled)
    }
}

#if JP_MINIJVM
private extension LocalTexture {
    var hasPixels: Bool {
        guard let pixel = texture.copyPixelBuffer() else { return false }
        pixel.release()
        return true
    }

    func snapshot() -> FlutterStandardTypedData? {
        guard let pixel = texture.copyPixelBuffer()?.takeRetainedValue(),
              CVPixelBufferLockBaseAddress(pixel, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(pixel, .readOnly) }
        guard let base = CVPixelBufferGetBaseAddress(pixel) else { return nil }
        let width = CVPixelBufferGetWidth(pixel) * 4
        let height = CVPixelBufferGetHeight(pixel)
        let stride = CVPixelBufferGetBytesPerRow(pixel)
        var data = Data(count: width * height)
        data.withUnsafeMutableBytes { (dest: UnsafeMutableRawBufferPointer) in
            guard let pointer = dest.baseAddress else { return }
            for row in 0..<height {
                pointer.advanced(by: row * width).copyMemory(
                    from: base.advanced(by: row * stride), byteCount: width)
            }
        }
        return FlutterStandardTypedData(bytes: data)
    }
}

private extension JpJpcPlugin {
    func nativeSession(_ id: Any?) -> NativeMidlet? {
        guard let key = (id as? NSNumber)?.int64Value else { return nil }
        return nativeMidlets[key]
    }

    func removeNative(_ midlet: NativeMidlet) {
        guard nativeMidlets.removeValue(forKey: midlet.id) != nil else { return }
        registry.unregisterTexture(midlet.id)
        let callbacks = midlet.stopResults
        midlet.stopResults.removeAll()
        callbacks.forEach { $0(nil) }
    }

    func startNative(_ arguments: Any?, result: @escaping FlutterResult) {
        guard let args = arguments as? [String: Any],
              let jar = args["jar"] as? String, let save = args["save"] as? String,
              let width = args["width"] as? Int, let height = args["height"] as? Int,
              let fps = args["fps"] as? Int, let sound = args["sound"] as? Bool,
              (1...4096).contains(width), (1...4096).contains(height),
              let bundle = Bundle(for: JpJpcPlugin.self).url(forResource: "jp_minijvm", withExtension: "bundle")
                ?? Bundle.main.url(forResource: "jp_minijvm", withExtension: "bundle"),
              let resources = Bundle(url: bundle)?.resourcePath else {
            result(FlutterError(code: "MIDLET_CONFIG", message: "Không mở được tài nguyên miniJVM", details: nil))
            return
        }
        do {
            let local = try LocalTexture(width: width, height: height)
            let id = registry.register(local.texture)
            guard id >= 0 else { throw JpcError.invalid("Unable to register MIDP texture") }
            guard let screen = jp_play_screen_create() else {
                registry.unregisterTexture(id)
                throw JpcError.invalid("Unable to allocate MIDP screen")
            }
            let midlet = NativeMidlet(id: id, texture: local, screen: screen)
            nativeMidlets[id] = midlet
            local.onFrame = { [weak self, weak midlet] in
                DispatchQueue.main.async { [weak self, weak midlet] in
                    guard let self = self, let midlet = midlet, self.nativeMidlets[id] === midlet,
                          !midlet.stopping else { return }
                    self.registry.textureFrameAvailable(id)
                }
            }
            nativeQueue.async { [self, midlet] in
                let code = autoreleasepool {
                    jp_ios_session_run(resources, jar, save, Int32(clamping: fps), sound ? 1 : 0,
                        JpIosTexture(
                            handle: UnsafeRawPointer(Unmanaged.passUnretained(midlet.texture).toOpaque()),
                            width: width, height: height, acquire: nativeAcquire,
                            stride: nativeStride, finish: nativeFinish), midlet.screen)
                }
                DispatchQueue.main.async { [self, midlet] in
                    midlet.finished = code
                    if midlet.stopping { removeNative(midlet) }
                }
            }
            result(id)
        } catch {
            result(failure(error))
        }
    }
}
#endif
