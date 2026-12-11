import Flutter
import UIKit
import AVKit
import AVFoundation
import CoreMedia
import CoreVideo
import CoreLocation
import UserNotifications

public class JpPipPlugin: NSObject, FlutterPlugin {
  private var impl: Any?
  private var channel: FlutterMethodChannel?

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(name: "jp_pip", binaryMessenger: registrar.messenger())
    let instance = JpPipPlugin()
    instance.channel = channel
    registrar.addMethodCallDelegate(instance, channel: channel)
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    if call.method == "appVersion" {
      result(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String)
      return
    }
    if call.method == "notify" {
      let a = call.arguments as? [String: Any]
      Notifier.post(title: (a?["title"] as? String) ?? "", body: (a?["body"] as? String) ?? "")
      result(nil)
      return
    }
    if call.method == "notifyClear" {
      Notifier.clear()
      result(nil)
      return
    }
    if call.method == "locStart" {
      DispatchQueue.main.async { LocKeep.shared.start(); result(nil) }
      return
    }
    if call.method == "locStop" {
      DispatchQueue.main.async { LocKeep.shared.stop(); result(nil) }
      return
    }
    guard #available(iOS 15.0, *) else {
      result(call.method == "supported" ? false : nil)
      return
    }
    if impl == nil {
      let pip = PipImpl()
      pip.onStopped = { [weak self] in self?.channel?.invokeMethod("didStop", arguments: nil) }
      impl = pip
    }
    let p = impl as! PipImpl
    switch call.method {
    case "supported":
      result(AVPictureInPictureController.isPictureInPictureSupported())
    case "setup":
      let args = call.arguments as? [String: Any]
      let auto = (args?["auto"] as? Bool) ?? true
      DispatchQueue.main.async { result(p.setup(auto: auto)) }
    case "frame":
      guard let args = call.arguments as? [String: Any],
            let data = args["data"] as? FlutterStandardTypedData,
            let w = args["w"] as? Int, let h = args["h"] as? Int else { result(nil); return }
      DispatchQueue.main.async {
        p.push(data.data, w, h, bgra: (args["bgra"] as? Bool) ?? false)
        result(nil)
      }
    case "isActive":
      DispatchQueue.main.async { result(p.pip?.isPictureInPictureActive ?? false) }
    case "start":
      DispatchQueue.main.async { p.start(result) }
    case "stop":
      DispatchQueue.main.async {
        p.pip?.stopPictureInPicture()
        result(nil)
      }
    case "dispose":
      DispatchQueue.main.async {
        p.teardown()
        result(nil)
      }
    default:
      result(FlutterMethodNotImplemented)
    }
  }
}

@available(iOS 15.0, *)
final class PipImpl: NSObject, AVPictureInPictureControllerDelegate, AVPictureInPictureSampleBufferPlaybackDelegate {
  private var displayLayer: AVSampleBufferDisplayLayer?
  private var hostView: UIView?
  private var pixelPool: CVPixelBufferPool?
  private var poolWidth = 0, poolHeight = 0
  var pip: AVPictureInPictureController?
  var onStopped: (() -> Void)?

  private var startResult: FlutterResult?
  private var startDeadline: DispatchTime = .now()
  private var startIssued = false

  func start(_ result: @escaping FlutterResult) {
    guard let p = pip, startResult == nil else { result(false); return }
    if p.isPictureInPictureActive { result(true); return }
    startResult = result
    startDeadline = .now() + 2
    startIssued = false
    checkStart(p)
  }

  private func checkStart(_ controller: AVPictureInPictureController) {
    guard pip === controller, startResult != nil else { return }
    if DispatchTime.now() >= startDeadline {
      finishStart(false)
      return
    }
    if !startIssued && controller.isPictureInPicturePossible {
      startIssued = true
      controller.startPictureInPicture()
    }
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { [weak self, weak controller] in
      guard let controller = controller else { return }
      self?.checkStart(controller)
    }
  }

  private func finishStart(_ started: Bool) {
    let result = startResult
    startResult = nil
    result?(started)
  }

  func pictureInPictureControllerDidStartPictureInPicture(_ controller: AVPictureInPictureController) {
    if pip === controller { finishStart(true) }
  }

  func pictureInPictureController(_ controller: AVPictureInPictureController,
                                  failedToStartPictureInPictureWithError error: Error) {
    if pip === controller { finishStart(false) }
  }

  private func keyWindow() -> UIWindow? {
    for scene in UIApplication.shared.connectedScenes {
      if let ws = scene as? UIWindowScene {
        if let w = ws.windows.first(where: { $0.isKeyWindow }) { return w }
        if let w = ws.windows.first { return w }
      }
    }
    return nil
  }

  func setup(auto: Bool) -> Bool {
    guard AVPictureInPictureController.isPictureInPictureSupported() else { return false }
    if pip != nil {
      if #available(iOS 14.2, *) { pip?.canStartPictureInPictureAutomaticallyFromInline = auto }
      return true
    }
    do {
      try AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback, options: [.mixWithOthers])
      try AVAudioSession.sharedInstance().setActive(true)
    } catch {}
    guard let win = keyWindow() else { return false }
    let host = UIView(frame: CGRect(x: 0, y: 0, width: 160, height: 120))
    host.isUserInteractionEnabled = false
    let layer = AVSampleBufferDisplayLayer()
    layer.frame = host.bounds
    layer.videoGravity = .resizeAspect
    host.layer.addSublayer(layer)
    win.insertSubview(host, at: 0)
    hostView = host
    displayLayer = layer
    let source = AVPictureInPictureController.ContentSource(sampleBufferDisplayLayer: layer, playbackDelegate: self)
    let c = AVPictureInPictureController(contentSource: source)
    c.delegate = self
    c.requiresLinearPlayback = true
    if #available(iOS 14.2, *) { c.canStartPictureInPictureAutomaticallyFromInline = auto }
    pip = c
    return true
  }

  func pictureInPictureControllerDidStopPictureInPicture(_ controller: AVPictureInPictureController) {
    if pip === controller { onStopped?() }
  }

  func teardown() {
    finishStart(false)
    pip?.stopPictureInPicture()
    pip = nil
    displayLayer?.removeFromSuperlayer()
    displayLayer = nil
    pixelPool = nil
    poolWidth = 0
    poolHeight = 0
    hostView?.removeFromSuperview()
    hostView = nil
  }

  func push(_ data: Data, _ w: Int, _ h: Int, bgra: Bool) {
    guard let layer = displayLayer, w > 0, h > 0, data.count >= w * h * 4 else { return }
    if layer.status == .failed { layer.flush() }
    guard layer.isReadyForMoreMediaData else { return }
    if pixelPool == nil || poolWidth != w || poolHeight != h {
      let attrs: [String: Any] = [
        kCVPixelBufferWidthKey as String: w,
        kCVPixelBufferHeightKey as String: h,
        kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
        kCVPixelBufferIOSurfacePropertiesKey as String: [:]
      ]
      var pool: CVPixelBufferPool?
      guard CVPixelBufferPoolCreate(kCFAllocatorDefault, nil, attrs as CFDictionary, &pool) == kCVReturnSuccess else { return }
      pixelPool = pool
      poolWidth = w
      poolHeight = h
    }
    var pb: CVPixelBuffer?
    guard let pool = pixelPool,
          CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &pb) == kCVReturnSuccess,
          let buf = pb,
          CVPixelBufferLockBaseAddress(buf, []) == kCVReturnSuccess else { return }
    if let base = CVPixelBufferGetBaseAddress(buf) {
      let bpr = CVPixelBufferGetBytesPerRow(buf)
      data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
        guard let src = raw.bindMemory(to: UInt8.self).baseAddress else { return }
        for y in 0..<h {
          let s = src + y * w * 4
          let d = base.assumingMemoryBound(to: UInt8.self) + y * bpr
          if bgra {
            d.update(from: s, count: w * 4)
            continue
          }
          for x in 0..<w {
            d[x * 4] = s[x * 4 + 2]
            d[x * 4 + 1] = s[x * 4 + 1]
            d[x * 4 + 2] = s[x * 4]
            d[x * 4 + 3] = 255
          }
        }
      }
    }
    CVPixelBufferUnlockBaseAddress(buf, [])
    var fmt: CMVideoFormatDescription?
    CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: buf, formatDescriptionOut: &fmt)
    guard let desc = fmt else { return }
    var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
    var sample: CMSampleBuffer?
    CMSampleBufferCreateReadyWithImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: buf, formatDescription: desc, sampleTiming: &timing, sampleBufferOut: &sample)
    guard let sb = sample else { return }
    if let arr = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true), CFArrayGetCount(arr) > 0 {
      let dict = unsafeBitCast(CFArrayGetValueAtIndex(arr, 0), to: CFMutableDictionary.self)
      CFDictionarySetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(), Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
    }
    layer.enqueue(sb)
  }

  // MARK: AVPictureInPictureSampleBufferPlaybackDelegate
  func pictureInPictureController(_ pictureInPictureController: AVPictureInPictureController, setPlaying playing: Bool) {}

  func pictureInPictureControllerTimeRangeForPlayback(_ pictureInPictureController: AVPictureInPictureController) -> CMTimeRange {
    return CMTimeRange(start: .negativeInfinity, duration: .positiveInfinity)
  }

  func pictureInPictureControllerIsPlaybackPaused(_ pictureInPictureController: AVPictureInPictureController) -> Bool {
    return false
  }

  func pictureInPictureController(_ pictureInPictureController: AVPictureInPictureController, didTransitionToRenderSize newRenderSize: CMVideoDimensions) {}

  func pictureInPictureController(_ pictureInPictureController: AVPictureInPictureController, skipByInterval skipInterval: CMTime, completion completionHandler: @escaping () -> Void) {
    completionHandler()
  }
}


/// Giữ app chạy nền bằng cập nhật vị trí độ chính xác thấp nhất (hiện biểu tượng định vị trên thanh trạng thái).
/// Vị trí không được đọc, lưu hay gửi đi đâu cả.
final class LocKeep: NSObject, CLLocationManagerDelegate {
  static let shared = LocKeep()
  private var mgr: CLLocationManager?
  private var wanted = false

  func start() {
    wanted = true
    if mgr == nil {
      let m = CLLocationManager()
      m.delegate = self
      m.desiredAccuracy = kCLLocationAccuracyThreeKilometers
      m.distanceFilter = CLLocationDistanceMax
      m.pausesLocationUpdatesAutomatically = false
      mgr = m
    }
    guard let m = mgr else { return }
    var st = CLAuthorizationStatus.notDetermined
    if #available(iOS 14.0, *) { st = m.authorizationStatus } else { st = CLLocationManager.authorizationStatus() }
    if st == .notDetermined {
      m.requestWhenInUseAuthorization()
    } else if st == .authorizedAlways || st == .authorizedWhenInUse {
      begin()
    }
  }

  private func begin() {
    guard let m = mgr else { return }
    m.allowsBackgroundLocationUpdates = true
    if #available(iOS 11.0, *) { m.showsBackgroundLocationIndicator = true }
    m.startUpdatingLocation()
  }

  func stop() {
    wanted = false
    mgr?.stopUpdatingLocation()
    mgr?.allowsBackgroundLocationUpdates = false
  }

  func locationManager(_ manager: CLLocationManager, didChangeAuthorization status: CLAuthorizationStatus) {
    if wanted && (status == .authorizedAlways || status == .authorizedWhenInUse) { begin() }
  }

  func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {}
  func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {}
}


/// Thông báo cục bộ "đang chạy" (logo app, không âm thanh). Cùng một mã nên thông báo sau thay thế thông báo trước.
enum Notifier {
  static let ident = "jp_running"

  static func post(title: String, body: String) {
    let c = UNUserNotificationCenter.current()
    c.requestAuthorization(options: [.alert]) { granted, _ in
      guard granted else { return }
      let content = UNMutableNotificationContent()
      content.title = title
      content.body = body
      content.threadIdentifier = ident
      let req = UNNotificationRequest(identifier: ident, content: content, trigger: nil)
      c.add(req, withCompletionHandler: nil)
    }
  }

  static func clear() {
    let c = UNUserNotificationCenter.current()
    c.removeDeliveredNotifications(withIdentifiers: [ident])
    c.removePendingNotificationRequests(withIdentifiers: [ident])
  }
}
