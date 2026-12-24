import Cocoa
import WebKit
let app=NSApplication.shared
let page=URL(fileURLWithPath:FileManager.default.currentDirectoryPath).appendingPathComponent("WorldPreview.html")
let win=NSWindow(contentRect:NSRect(x:0,y:0,width:1600,height:840),styleMask:[.titled],backing:.buffered,defer:false)
let view=WKWebView(frame:NSRect(x:0,y:0,width:1600,height:840));win.contentView=view;win.makeKeyAndOrderFront(nil)
class Delegate:NSObject,WKNavigationDelegate {
func webView(_ webView:WKWebView,didFinish navigation:WKNavigation!){
 DispatchQueue.main.asyncAfter(deadline:.now()+2){self.run(webView,0)}
}
let tests=[("water-network","focusArea(-1);$('transit').checked=true;draw()"),("floating-city","focusArea(8)"),("headland-new","X=3190;Y=1020;K=B*14;draw()"),("landscape","X=2500;Y=700;K=B*2;draw()")]
func run(_ v:WKWebView,_ i:Int){
 if i==tests.count {exit(0)}
 let (n,js)=tests[i]
 v.evaluateJavaScript(js){_,err in
 print(n,err as Any)
 DispatchQueue.main.asyncAfter(deadline:.now()+0.4){
 v.takeSnapshot(with:nil){im,err in
 if let data=im?.tiffRepresentation,let rep=NSBitmapImageRep(data:data),let png=rep.representation(using:.png,properties:[:]){try! png.write(to:URL(fileURLWithPath:"World/check-"+n+".png"))}
 self.run(v,i+1)
 }}
 }
}
}
let delegate=Delegate();view.navigationDelegate=delegate;view.loadFileURL(page,allowingReadAccessTo:page.deletingLastPathComponent())
DispatchQueue.main.asyncAfter(deadline:.now()+40){exit(2)};app.run()
