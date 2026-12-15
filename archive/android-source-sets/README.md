# archive/android-source-sets（0.7.0 整理）

这两个目录原本在 `shared/src/` 下：

- `androidMain/`（9 个文件，约 1.2k 行）
- `androidUnitTest/`（13 个文件，约 0.4k 行）

**移到这里的原因**：本仓库的 `shared/build.gradle.kts` 已只保留 iOS / macOS 三个 target（`iosArm64`、`iosSimulatorArm64`、`macosArm64`），
`androidMain` / `androidUnitTest` 不参与任何编译，属死代码，留着只会让 IDE 索引与 grep 噪声变大（0.7.0 计划 E2）。

**没有删除**：`shared/build.gradle.kts.upstream` 仍保留上游配置；若要恢复 Android target，把这两个目录搬回 `shared/src/` 即可。

```bash
git mv archive/android-source-sets/androidMain shared/src/androidMain
git mv archive/android-source-sets/androidUnitTest shared/src/androidUnitTest
cp shared/build.gradle.kts.upstream shared/build.gradle.kts
```
