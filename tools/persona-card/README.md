# 敲敲通用人设卡 v1

用 Safari 或 Chrome 打开同目录的 index.html 即可使用。无需安装，也没有联网或模型请求。可将 HTML 单独分享给其他人。手机文件预览器可能不执行脚本，建议用电脑浏览器制作。

## 第一次制作

1. 点「试用示例」查看合成角色弦音，或直接填表。也可以在快速起草区域输入以下文字，点击「整理成档案」。
2. 校对姓名、经历、原则、特征和反应。自然语言使用本地规则，未识别的句子一般保留在背景里。自动赋予的 0.75 只是初稿。角色说话和行为仍受模型和运行时影响。
3. 展开「检查完整 JSON」，检查是否写入私人信息。点击「下载通用人设卡」。关闭页面会丢失未下载的改动。
4. 把 JSON 放进 iPhone 的「文件」，在支持通用卡的敲敲版本中进入「设置 → 数据与备份 → 角色卡 → 导入人设卡」。核对后选择「新建并启用」。不会自动替换同名角色。

> 她叫弦音，是六分街的修理师。称号：旧物医生。所属：六分街。她性格温暖、好奇。她重视承诺、独立判断。遇到分歧时，她会先听完再解释。打烊后喜欢收集城市里的声音。原作事实：没有读心能力。

## 最小示例

```json
{
  "format": "knockknock.persona",
  "version": 1,
  "name": "弦音",
  "title": "",
  "profile": {
    "schema_version": 1,
    "identity": { "role": "修理师" }
  }
}
```

## 字段速查

文件使用 UTF-8 JSON，最大 96 KiB。外层五个字段必须存在。名字不能为空且最长 64 个 UTF-16 单元，称号可为空且最长 128 个单元。人格按应用规范化后上限为 65536 个字符。只提供认识的字段，以下人格内容至少填写一项。

| profile 字段 | 填写方式 |
| --- | --- |
| identity | role 为身份文字，background 和 affiliation 分别为背景和归属的字符串数组 |
| core_traits | 每项有唯一 id、0 到 1 的 level 和说明 note |
| values | 每项有不重复的原则 value、正整数 priority 和说明 note。1 优先级最高 |
| social_traits | 每项有唯一 id、0 到 1 的 level 和社交表现 behavior |
| behavioral_patterns | 每项填写情境 situation 和反应 tendency |
| canon_constraints | 已知设定和不可改变的事实组成的字符串数组 |
| extra_dimensions | 每项填写专属特征 id 和说明 note |

常用标识有 warmth 温暖、reserve 克制、initiative 主动、assertiveness 坚定、expressiveness 表达、sociability 社交和 curiosity 好奇。自定义标识可以保存，不保证有专门的行为规则。不要将私人对话、密钥或用户关系写进文字。不要附加私人语言画像引用、备注、头像或其他备份字段。此格式与私人角色备份 ZIP、裸人格草稿 JSON 不通用。

编辑器按单行字段读写，多行单项内容需要先拆分。示例文件 example.persona.json 由本页自动整理生成。
