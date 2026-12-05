@testable import Noah
import SwiftUI
import Testing
import UIKit

@Suite(.serialized)
@MainActor
struct AdaptiveLayoutTests {
    final class Responder: UITextField {
        var hasFocus = false
        override var isFirstResponder: Bool { hasFocus }
        override func becomeFirstResponder() -> Bool { hasFocus = true; return true }
        override func resignFirstResponder() -> Bool { hasFocus = false; return true }
    }
    final class Focus { var index: Int? }

    @Test func recoveryFocusChangesRunAfterTheSwiftUIUpdate() async throws {
        let focus = Focus()
        let binding = Binding<Int?>(get: { focus.index }, set: { focus.index = $0 })
        let wrapper = RecoveryWordField(text: .constant(""), index: 0, focusedWord: binding)
        let coordinator = wrapper.makeCoordinator()
        let field = Responder()
        field.hasFocus = true
        coordinator.updateFocus(field)
        #expect(field.hasFocus)
        try await Task.sleep(for: .milliseconds(20))
        #expect(!field.hasFocus)
        focus.index = 0
        coordinator.updateFocus(field)
        focus.index = 1 // A stale queued request must not steal focus back.
        try await Task.sleep(for: .milliseconds(20))
        #expect(!field.hasFocus)
        coordinator.textFieldDidBeginEditing(field)
        #expect(focus.index == 0)
    }
}
