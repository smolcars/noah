import ImageIO
import UIKit
import UniformTypeIdentifiers

/// LUD-06 permits a single inline PNG or JPEG. An unusable thumbnail never invalidates the recipient.
enum LnurlPayImage {
    private static let types: Set = ["image/png;base64", "image/jpeg;base64"]

    static func decode(_ metadata: String) -> UIImage? {
        guard let entries = try? JSONSerialization.jsonObject(with: Data(metadata.utf8)) as? [Any] else { return nil }
        // Other metadata types can carry arbitrary JSON values.
        var encoded: String?
        for case let entry as [Any] in entries {
            guard let key = entry.first as? String, types.contains(key) else { continue }
            guard encoded == nil, entry.count >= 2, let base64 = entry[1] as? String else { return nil }
            encoded = base64
        }
        return encoded.flatMap(decodeBase64)
    }

    static func decodeBase64(_ encoded: String) -> UIImage? {
        // ZBD labels JPEGs as PNG. Require a supported label and a supported image independently.
        guard encoded.utf8.count <= 136536, let data = Data(base64Encoded: encoded),
              data.count <= 100 * 1024, let source = CGImageSourceCreateWithData(data as CFData, nil),
              let type = CGImageSourceGetType(source) as String?, type == UTType.png.identifier || type == UTType.jpeg.identifier,
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int, (1...4096).contains(width),
              let height = properties[kCGImagePropertyPixelHeight] as? Int, (1...4096).contains(height)
        else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: min(256, max(width, height)), kCGImageSourceShouldCacheImmediately: true,
        ]
        guard let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        let size = min(thumbnail.width, thumbnail.height)
        let square = CGRect(x: (thumbnail.width - size) / 2, y: (thumbnail.height - size) / 2, width: size, height: size)
        return thumbnail.cropping(to: square).map { UIImage(cgImage: $0) }
    }
}
