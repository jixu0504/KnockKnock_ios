import Cocoa
import WebKit
let app=NSApplication.shared
let page=URL(fileURLWithPath:FileManager.default.currentDirectoryPath).appendingPathComponent("KnockNav.html")
let view=WKWebView(frame:NSRect(x:0,y:0,width:390,height:844))
class Delegate:NSObject,WKNavigationDelegate{
 func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!){
  webView.evaluateJavaScript("""
  (()=>{KnockNav.configure({theme:'dark',topBar:false});document.getElementById('finish').click();document.querySelector('[data-i="1"]').click();document.getElementById('begin').click();return document.getElementById('cue').textContent+' '+document.getElementById('metersLeft').textContent})()
  """){result,error in print(result ?? "nil",error as Any);exit(error == nil ? 0:1)}
 }
}
let delegate=Delegate()
view.navigationDelegate=delegate
view.loadFileURL(page,allowingReadAccessTo:page.deletingLastPathComponent())
DispatchQueue.main.asyncAfter(deadline:.now()+25){exit(2)}
app.run()
