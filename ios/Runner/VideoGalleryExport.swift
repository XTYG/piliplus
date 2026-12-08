import AVFoundation
import Flutter
import Photos
import UIKit

final class VideoGalleryExport: NSObject, FlutterPlugin {
  private enum ExportError: String, Error {
    case permissionDenied = "permission_denied"
    case missingFile = "missing_file"
    case unsupportedMedia = "unsupported_media"
    case saveFailed = "save_failed"
  }

  static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(
      name: "com.example.piliplus/video_gallery",
      binaryMessenger: registrar.messenger()
    )
    registrar.addMethodCallDelegate(VideoGalleryExport(), channel: channel)
  }

  func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    guard call.method == "saveVideo" else {
      result(FlutterMethodNotImplemented)
      return
    }
    guard let arguments = call.arguments as? [String: Any],
          let videoPath = arguments["videoPath"] as? String,
          let fileName = arguments["fileName"] as? String else {
      result(FlutterError(code: "invalid_arguments", message: nil, details: nil))
      return
    }

    let video = URL(fileURLWithPath: videoPath)
    let audio = (arguments["audioPath"] as? String).map { URL(fileURLWithPath: $0) }
    let isDash = arguments["isDash"] as? Bool == true
    Task {
      do {
        try await Self.save(video: video, audio: audio, isDash: isDash, fileName: fileName)
        await MainActor.run { result(nil) }
      } catch {
        let code = (error as? ExportError ?? .saveFailed).rawValue
        let message = error.localizedDescription
        await MainActor.run { result(FlutterError(code: code, message: message, details: nil)) }
      }
    }
  }

  private static func save(video: URL, audio: URL?, isDash: Bool, fileName: String) async throws {
    let files = FileManager.default
    guard files.fileExists(atPath: video.path),
          audio.map({ files.fileExists(atPath: $0.path) }) ?? true else {
      throw ExportError.missingFile
    }
    let authorization = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
    guard authorization == .authorized || authorization == .limited else {
      throw ExportError.permissionDenied
    }

    if !isDash, await canSaveToPhotos(video) {
      try await addToPhotos(video, fileName: fileName)
      return
    }

    let workingDirectory = files.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try files.createDirectory(at: workingDirectory, withIntermediateDirectories: false)
    defer { try? files.removeItem(at: workingDirectory) }

    let asset: AVAsset
    if isDash {
      // AVFoundation uses the extension to identify the container of DASH inputs.
      let videoInput = workingDirectory.appendingPathComponent("video.mp4")
      try stageInput(video, as: videoInput)
      let composition = AVMutableComposition()
      try await insertTrack(.video, from: videoInput, into: composition)
      if let audio {
        let audioInput = workingDirectory.appendingPathComponent("audio.m4a")
        try stageInput(audio, as: audioInput)
        try await insertTrack(.audio, from: audioInput, into: composition)
      }
      asset = composition
    } else {
      asset = AVURLAsset(url: video)
    }

    let output = workingDirectory.appendingPathComponent("export.mp4")
    try await exportMP4(asset, to: output)
    try await addToPhotos(output, fileName: fileName)
  }

  private static func addToPhotos(_ video: URL, fileName: String) async throws {
    try await PHPhotoLibrary.shared().performChanges {
      let request = PHAssetCreationRequest.forAsset()
      let options = PHAssetResourceCreationOptions()
      options.originalFilename = fileName
      request.addResource(with: .video, fileURL: video, options: options)
    }
  }

  @MainActor
  private static func canSaveToPhotos(_ video: URL) -> Bool {
    UIVideoAtPathIsCompatibleWithSavedPhotosAlbum(video.path)
  }

  private static func stageInput(_ source: URL, as destination: URL) throws {
    do {
      try FileManager.default.linkItem(at: source, to: destination)
    } catch {
      try FileManager.default.copyItem(at: source, to: destination)
    }
  }

  private static func insertTrack(
    _ type: AVMediaType, from url: URL, into composition: AVMutableComposition
  ) async throws {
    let asset = AVURLAsset(url: url)
    let track: AVAssetTrack?
    if #available(iOS 15, *) {
      track = try await asset.loadTracks(withMediaType: type).first
    } else {
      track = asset.tracks(withMediaType: type).first
    }
    guard let track,
          let destination = composition.addMutableTrack(
            withMediaType: type, preferredTrackID: kCMPersistentTrackID_Invalid
          ) else {
      throw ExportError.unsupportedMedia
    }

    let range: CMTimeRange
    if #available(iOS 15, *) {
      range = try await track.load(.timeRange)
      if type == .video { destination.preferredTransform = try await track.load(.preferredTransform) }
    } else {
      range = track.timeRange
      if type == .video { destination.preferredTransform = track.preferredTransform }
    }
    guard range.duration > .zero else { throw ExportError.unsupportedMedia }
    try destination.insertTimeRange(range, of: track, at: CMTimeMaximum(range.start, .zero))
  }

  private static func exportMP4(_ asset: AVAsset, to output: URL) async throws {
    for preset in [AVAssetExportPresetPassthrough, AVAssetExportPresetHighestQuality] {
      guard let session = AVAssetExportSession(asset: asset, presetName: preset),
            session.supportedFileTypes.contains(.mp4) else { continue }

      do {
        try await session.export(to: output, as: .mp4)
        if await canSaveToPhotos(output) { return }
      } catch {
        if (error as? AVError)?.code == .diskFull { throw error }
      }
      if FileManager.default.fileExists(atPath: output.path) {
        try FileManager.default.removeItem(at: output)
      }
    }
    throw ExportError.unsupportedMedia
  }
}
