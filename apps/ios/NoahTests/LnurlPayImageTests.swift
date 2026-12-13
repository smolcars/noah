@testable import Noah
import Testing
import UIKit

struct LnurlPayImageTests {
    @Test func sharedMetadataProducesBoundedSquareThumbnailsOrFallback() throws {
        for item in try Fixtures.load("lnurl-pay-images", input: String.self, expected: Int.self) {
            let image = LnurlPayImage.decode(item.input)?.cgImage
            #expect((image?.width ?? 0) == item.expected, "\(item.name)")
            #expect((image?.height ?? 0) == item.expected, "\(item.name)")
        }
    }
}
