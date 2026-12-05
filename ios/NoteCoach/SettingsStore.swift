import Foundation
import Shared

/// App settings persisted in UserDefaults — the server URL/key testers enter,
/// the diagnostics toggle, and the practice mode.
final class SettingsStore: ObservableObject {
    static let shared = SettingsStore()

    @Published var apiUrl: String {
        didSet { UserDefaults.standard.set(apiUrl, forKey: "api_url") }
    }
    @Published var apiKey: String {
        didSet { UserDefaults.standard.set(apiKey, forKey: "api_key") }
    }
    @Published var diagRecording: Bool {
        didSet { UserDefaults.standard.set(diagRecording, forKey: "diag_recording") }
    }
    @Published var strictChecking: Bool {
        didSet { UserDefaults.standard.set(strictChecking, forKey: "strict_checking") }
    }

    private init() {
        let d = UserDefaults.standard
        apiUrl = d.string(forKey: "api_url") ?? Defaults.shared.apiUrl
        apiKey = d.string(forKey: "api_key") ?? Defaults.shared.apiKey
        diagRecording = d.bool(forKey: "diag_recording")
        strictChecking = d.bool(forKey: "strict_checking")
        if !d.bool(forKey: "strict_checking_set") {
            strictChecking = true
            d.set(true, forKey: "strict_checking_set")
        }
    }

    /// Stable per-install id (persisted), so a restarted app re-attaches to the
    /// demo session slot it owns instead of being refused as "another device".
    static var deviceId: String {
        let d = UserDefaults.standard
        if let existing = d.string(forKey: "device_id") { return existing }
        let id = UUID().uuidString
        d.set(id, forKey: "device_id")
        return id
    }

    func apiClient() -> ApiClient {
        ApiClient(baseUrl: apiUrl, apiKey: apiKey, deviceId: SettingsStore.deviceId)
    }
}
