import Cocoa
import WebKit
let app=NSApplication.shared
let page=URL(fileURLWithPath:FileManager.default.currentDirectoryPath).appendingPathComponent("WorldPreview.html")
let win=NSWindow(contentRect:NSRect(x:0,y:0,width:1600,height:840),styleMask:[.titled],backing:.buffered,defer:false)
let view=WKWebView(frame:NSRect(x:0,y:0,width:1600,height:840))
win.contentView=view
win.makeKeyAndOrderFront(nil)
class Delegate:NSObject,WKNavigationDelegate{
 let view:WKWebView
 init(_ v:WKWebView){view=v}
 func webView(_ webView:WKWebView,didFinish navigation:WKNavigation!){
  DispatchQueue.main.asyncAfter(deadline:.now()+2){
   self.view.takeSnapshot(with:nil){image,error in
    guard let image,let data=image.tiffRepresentation,let rep=NSBitmapImageRep(data:data),let png=rep.representation(using:.png,properties:[:]) else{print(error as Any);exit(2)}
    try! png.write(to:URL(fileURLWithPath:"WorldPreview.png"))
    print("snapshot complete")
    exit(0)
   }
  }
 }
}
let delegate=Delegate(view);view.navigationDelegate=delegate
view.loadFileURL(page,allowingReadAccessTo:page.deletingLastPathComponent())
DispatchQueue.main.asyncAfter(deadline:.now()+40){exit(2)}
app.run()
