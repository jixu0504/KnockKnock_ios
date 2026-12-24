import Cocoa
import WebKit
let app=NSApplication.shared
let page=URL(fileURLWithPath:FileManager.default.currentDirectoryPath).appendingPathComponent("WorldNav.html")
let win=NSWindow(contentRect:NSRect(x:0,y:0,width:1200,height:760),styleMask:[.titled],backing:.buffered,defer:false)
let view=WKWebView(frame:NSRect(x:0,y:0,width:1200,height:760));win.contentView=view;win.makeKeyAndOrderFront(nil)
class Delegate:NSObject,WKNavigationDelegate {
 let tests=[("navhome","draw()"),("net","document.getElementById('layers').click();document.getElementById('routeSwitch').click();draw()"),("route","window.showPlace(D.pois.find(p=>p.id==='poi-001'));document.getElementById('asEnd').click()"),("playing","document.getElementById('begin').click()"),("playing-dark","setTheme('dark');draw()")]
 func webView(_ v:WKWebView,didFinish n:WKNavigation!){DispatchQueue.main.asyncAfter(deadline:.now()+1){self.run(v,0)}}
 func run(_ v:WKWebView,_ i:Int){if i==tests.count {exit(0);return};let (name,js)=tests[i];v.evaluateJavaScript(js){_,error in print(name,error as Any);DispatchQueue.main.asyncAfter(deadline:.now()+0.25){v.takeSnapshot(with:nil){image,_ in if let data=image?.tiffRepresentation,let rep=NSBitmapImageRep(data:data),let png=rep.representation(using:.png,properties:[:]){try! png.write(to:URL(fileURLWithPath:"World/check-"+name+".png"))};self.run(v,i+1)}}}}
}
let delegate=Delegate();view.navigationDelegate=delegate;view.loadFileURL(page,allowingReadAccessTo:page.deletingLastPathComponent());DispatchQueue.main.asyncAfter(deadline:.now()+30){exit(2)};app.run()
