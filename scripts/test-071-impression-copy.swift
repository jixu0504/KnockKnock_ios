import Foundation

// Run this with the ImpressionCopy enum extracted from ImpressionsClient.swift;
// the remainder of that file imports the iOS Shared framework.
@main struct ImpressionCopyCheck {
    static func main() {
        func render(_ text: String) -> String { ImpressionCopy.render(text, raw: "", predicate: "") }

        for placeholder in ["你喜欢汇总", "relationship答应过汇总", "USER学习汇总", "fact:positive:user|prefer|汇总|q=周末"] {
            precondition(render(placeholder) == ImpressionCopy.unavailable, "internal placeholder escaped")
        }
        precondition(render("我正在写本周汇总") == "我正在写本周汇总", "natural language was removed")

        let circumstances = render("fact:positive:user|prefer|咖啡|q=早餐,不加糖")
        precondition(circumstances == "你喜欢咖啡（条件：早餐、不加糖）", "context was silently removed")
        let other = render(#"{"subject":"user","predicate":"prefer","object":"咖啡","polarity":"negative","qualifiers":["睡前"]}"#)
        precondition(other.contains("否定") && other.hasSuffix("（条件：睡前）") && !other.contains("你喜欢"), "negative observation became affirmation")

        let archived = render(#"{"summary":"fact:positive:user|study|法语"}"#)
        precondition(archived == "你在学法语", "serialized record remained in backup summary")
        precondition(render("{partial JSON") == "这条印象还需要确认。", "broken record escaped")
        precondition(ImpressionCopy.paragraphs("我还需要多了解你。\n\n  你提过早餐喝咖啡。  \n") ==
                     ["我还需要多了解你。", "你提过早餐喝咖啡。"], "details lost its natural-language paragraph")
        print("Impression copy PASS")
    }
}
