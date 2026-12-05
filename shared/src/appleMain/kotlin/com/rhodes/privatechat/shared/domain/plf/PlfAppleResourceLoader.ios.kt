package com.rhodes.privatechat.shared.domain.plf

import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfFile

/**
 * apple 端资源读取：从 App bundle 读 `plf_builtin_samples.json`。
 *
 * 注意（集成前提）：Shared 是 static framework，资源不会自动打包；
 * 需要由 Xcode 把 `shared/src/commonMain/resources/plf_builtin_samples.json`
 * 加进 App target 的 Copy Bundle Resources（与头像 `avatar_XX.png` 的接法一致）。
 * 读不到时返回 null → [PlfBuiltinSamples.load] 静默为空，PLF 只用用户粘贴样本。
 */
object PlfAppleResourceLoader : PlfResourceLoader {

    override fun read(name: String): String? {
        val bundle = NSBundle.mainBundle
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        val path = bundle.pathForResource(base, ofType = ext.ifEmpty { null })
            ?: bundle.pathForResource(base, ofType = null)
            ?: bundle.pathForResource(name, ofType = null)
            ?: return null
        val data: NSData = NSData.dataWithContentsOfFile(path) ?: return null
        return NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString()
    }
}