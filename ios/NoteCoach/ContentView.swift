import SwiftUI

/// Root tab layout: Library / Settings. Practice is reached through a library song.
struct ContentView: View {
    var body: some View {
        TabView {
            LibraryScreen()
                .tabItem { Label("Library", systemImage: "music.note.list") }
            ImportScreen()
                .tabItem { Label("Scan", systemImage: "camera.viewfinder") }
            SettingsScreen()
                .tabItem { Label("Settings", systemImage: "gearshape") }
        }
    }
}
