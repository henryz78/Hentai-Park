import Foundation
import Combine
import ParkCore

/// All windows share one check. Cancellation during a scene transition is not a failed export.
@MainActor final class ScheduledBackupStatus: ObservableObject {
    @Published private(set) var failed = false
    private var checking = false

    func check(_ session: ProgressSession) async {
        guard !checking, !Task.isCancelled else { return }
        checking = true
        defer { checking = false }
        do {
            try await session.checkScheduledBackup()
            failed = false
        } catch {
            if !Task.isCancelled { failed = true }
        }
    }
}
