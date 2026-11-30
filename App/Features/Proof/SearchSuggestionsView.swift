import SwiftUI
import WebKit

/// Google's Search Suggestions for a grounded answer (`searchEntryPoint.renderedContent`).
///
/// The display rules (docs/API-NOTES.md §2) say the snippet must be shown exactly as provided, as wide as the
/// answer, whenever the answer is shown, and a tap must go straight to Google's results page. So the HTML and
/// CSS are loaded untouched into a web view (it follows light / dark by itself); page scripts are off, nothing
/// is restyled, and a tapped link opens in the browser with no step in between. Nothing else is loaded: any
/// other navigation is cancelled.
struct SearchSuggestionsView: View {
    let html: String
    @State private var height: CGFloat = 56

    var body: some View {
        SuggestionsWeb(html: html, height: $height)
            .frame(maxWidth: .infinity)
            .frame(height: height)
            .accessibilityElement(children: .contain)
            .accessibilityLabel(Text("Google Search suggestions"))
    }
}

@MainActor
final class SuggestionsCoordinator: NSObject, WKNavigationDelegate {
    var height: Binding<CGFloat>
    var loaded: String?

    init(height: Binding<CGFloat>) {
        self.height = height
    }

    static func page(_ html: String) -> String {
        "<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
            + "<meta name=\"color-scheme\" content=\"light dark\"><style>html,body{margin:0;padding:0;background:transparent}</style></head><body>"
            + html + "</body></html>"
    }

    static func makeWebView(delegate: SuggestionsCoordinator) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.defaultWebpagePreferences.allowsContentJavaScript = false
        config.websiteDataStore = .nonPersistent()
        let view = WKWebView(frame: .zero, configuration: config)
        view.navigationDelegate = delegate
        #if os(iOS)
            view.isOpaque = false
            view.backgroundColor = .clear
            view.scrollView.backgroundColor = .clear
            view.scrollView.bounces = false
        #else
            view.setValue(false, forKey: "drawsBackground")
        #endif
        return view
    }

    func load(_ html: String, into view: WKWebView) {
        guard loaded != html else { return }
        loaded = html
        view.loadHTMLString(Self.page(html), baseURL: nil)
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction) async -> WKNavigationActionPolicy {
        // The snippet itself (about:blank) may load; a tapped link goes straight to the browser.
        guard action.navigationType == .linkActivated else {
            return action.request.url?.scheme == "about" ? .allow : .cancel
        }
        if let url = action.request.url, let scheme = url.scheme?.lowercased(), scheme == "https" || scheme == "http" {
            #if os(iOS)
                await UIApplication.shared.open(url)
            #else
                NSWorkspace.shared.open(url)
            #endif
        }
        return .cancel
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation?) {
        webView.evaluateJavaScript("document.documentElement.scrollHeight") { [weak self] value, _ in
            guard let h = value as? CGFloat else { return }
            Task { @MainActor in self?.height.wrappedValue = min(max(h, 44), 220) }
        }
    }
}

#if os(iOS)
    private struct SuggestionsWeb: UIViewRepresentable {
        let html: String
        @Binding var height: CGFloat

        func makeCoordinator() -> SuggestionsCoordinator { SuggestionsCoordinator(height: $height) }
        func makeUIView(context: Context) -> WKWebView { SuggestionsCoordinator.makeWebView(delegate: context.coordinator) }
        func updateUIView(_ view: WKWebView, context: Context) { context.coordinator.load(html, into: view) }
    }
#else
    private struct SuggestionsWeb: NSViewRepresentable {
        let html: String
        @Binding var height: CGFloat

        func makeCoordinator() -> SuggestionsCoordinator { SuggestionsCoordinator(height: $height) }
        func makeNSView(context: Context) -> WKWebView { SuggestionsCoordinator.makeWebView(delegate: context.coordinator) }
        func updateNSView(_ view: WKWebView, context: Context) { context.coordinator.load(html, into: view) }
    }
#endif

#Preview("Search suggestions") {
    SearchSuggestionsView(html: ProofSamples.demoEntryPoint).padding().background(Palette.bg)
}
