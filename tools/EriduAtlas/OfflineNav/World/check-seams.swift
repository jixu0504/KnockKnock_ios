import Cocoa
import WebKit
let app=NSApplication.shared
let page=URL(fileURLWithPath:FileManager.default.currentDirectoryPath).appendingPathComponent("WorldPreview.html")
let win=NSWindow(contentRect:NSRect(x:0,y:0,width:1200,height:720),styleMask:[.titled],backing:.buffered,defer:false)
let view=WKWebView(frame:NSRect(x:0,y:0,width:1200,height:720));win.contentView=view;win.makeKeyAndOrderFront(nil)
class Delegate:NSObject,WKNavigationDelegate {func webView(_ v:WKWebView,didFinish n:WKNavigation!){DispatchQueue.main.asyncAfter(deadline:.now()+1){v.evaluateJavaScript("setTheme('dark');X=2664;Y=1180;K=13;draw()") {_,e in print(e as Any);DispatchQueue.main.asyncAfter(deadline:.now()+0.5){v.takeSnapshot(with:nil){im,_ in if let d=im?.tiffRepresentation,let r=NSBitmapImageRep(data:d),let p=r.representation(using:.png,properties:[:]){try! p.write(to:URL(fileURLWithPath:"World/check-seams-zoom.png"))};exit(0)}}}}}}
let d=Delegate();view.navigationDelegate=d;view.loadFileURL(page,allowingReadAccessTo:page.deletingLastPathComponent());DispatchQueue.main.asyncAfter(deadline:.now()+20){exit(2)};app.run()
