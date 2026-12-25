import Foundation

/// Decides whether stopping a not-yet-replied turn should put its original text back in the composer.
/// A newer draft always wins, and once reply content has been delivered the sent text is not restored.
enum CancelDraftRestorationPolicy {
    static func textToRestore(
        sentText: String?,
        hasReplyContent: Bool,
        currentDraft: String
    ) -> String? {
        guard let sentText, !hasReplyContent else { return nil }
        guard currentDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return sentText
    }
}
