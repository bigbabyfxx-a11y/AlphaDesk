import SwiftUI

@main
struct AlphaDeskIOSApp: App {
    @StateObject private var state = AppState()

    var body: some Scene {
        WindowGroup {
            TabView {
                FuturesRankView(state: state)
                    .tabItem {
                        Label("合约异动", systemImage: "flame.fill")
                    }

                BSCChipView(state: state)
                    .tabItem {
                        Label("BSC筹码", systemImage: "chart.pie.fill")
                    }

                HourlyBriefView(state: state)
                    .tabItem {
                        Label("1h战报", systemImage: "paperplane.fill")
                    }
            }
            .tint(Theme.emerald)
            .preferredColorScheme(.dark)
        }
    }
}
