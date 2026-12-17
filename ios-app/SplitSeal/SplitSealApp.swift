import SwiftUI

@main
struct SplitSealApp: App {
    /// Push (Push.swift): PushKit and CallKit set up as the app starts.
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        WindowGroup {
            ContentView().preferredColorScheme(.dark)
        }
    }
}
