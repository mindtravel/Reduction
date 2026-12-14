import AppKit
import WebKit

// 使用独立桌面服务和随应用分发的图标，不发送聊天消息。
@main
struct ImagePreviewCheck {
    @MainActor static func main() async throws {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        let window = NSWindow(contentRect:NSRect(x:0,y:0,width:420,height:610),
                              styleMask:[.titled,.closable],backing:.buffered,defer:false)
        let web = WKWebView(frame:window.contentView!.bounds)
        window.contentView = web
        window.makeKeyAndOrderFront(nil)
        defer { window.orderOut(nil) }
        let url = URL(string:"http://127.0.0.1:18780/")!
        web.load(URLRequest(url:url))
        for _ in 0..<150 {
            try await Task.sleep(for:.milliseconds(100))
            if !web.isLoading, try await web.evaluateJavaScript("!!window.ReductionChatStream") as? Bool == true { break }
        }
        _ = try await web.callAsyncJavaScript("""
            const ui = await import('/js/ui/ui.js');
            const pictures = await import('/js/features/chat/pictures.js');
            ui.showTextMode();
            const response = await fetch('/plugins/icons/arxiv.png');
            if (!response.ok) throw Error('读取图片失败');
            await pictures.add([new File([await response.blob()],'arxiv.png',{type:'image/png'})]);
            await document.querySelector('.picture-thumb img').decode();
            """,arguments:[:],in:nil,contentWorld:.page)
        for action in ["PIC2","PIC3","PIC4"] {
            let visible = try await web.callAsyncJavaScript("""
                const source = document.querySelector('.picture-thumb img');
                source.click();
                const preview = document.querySelector('.desktop-image-preview[open]');
                const picture = preview.querySelector('img');
                await picture.decode();
                const box = preview.querySelector('button').getBoundingClientRect();
                return picture.src === source.src && picture.naturalWidth > 0 &&
                  box.width > 0 && box.height > 0 && box.right <= innerWidth && box.top >= 0 &&
                  document.elementFromPoint(box.x+5,box.y+5) === preview.querySelector('button');
                """,arguments:[:],in:nil,contentWorld:.page)
            precondition(visible as? Bool == true && web.url == url)
            print("REDUCTION_VIEW_TRACE PIC1 Preview")
            if action == "PIC3" {
                window.makeFirstResponder(web)
                for type in [NSEvent.EventType.keyDown, .keyUp] {
                    window.sendEvent(NSEvent.keyEvent(with:type,location:.zero,modifierFlags:[],
                        timestamp:ProcessInfo.processInfo.systemUptime,windowNumber:window.windowNumber,
                        context:nil,characters:"\u{1b}",charactersIgnoringModifiers:"\u{1b}",isARepeat:false,keyCode:53)!)
                }
            } else {
                let selector = action == "PIC2" ? ".desktop-image-preview button" : ".desktop-image-preview"
                _ = try await web.callAsyncJavaScript("document.querySelector(selector).click()",
                    arguments:["selector":selector],in:nil,contentWorld:.page)
            }
            try await Task.sleep(for:.milliseconds(250))
            let closed = try await web.evaluateJavaScript("""
                !document.querySelector('.desktop-image-preview') &&
                document.querySelector('.picture-thumb img').naturalWidth > 0 && window.scrollY === 0
                """)
            precondition(closed as? Bool == true && web.url == url)
            print("REDUCTION_VIEW_TRACE \(action) Page")
        }
    }
}
