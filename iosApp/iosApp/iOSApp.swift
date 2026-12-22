import SwiftUI

@main
struct iOSApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
                .ignoresSafeArea()   // Compose handles safe-area insets itself (WindowInsets.safeDrawing)
        }
    }
}
