package bench;

/**
 * 提及样本：注释、注解字符串、普通字符串字面量、真正未被提及的方法。
 */
@SuppressWarnings("commentMentions: commentOnlyMethod annotationOnlyMethod")
public class MentionSamples {
    // commentOnlyMethod 只在注释里出现
    @SuppressWarnings("annotationOnlyMethod")
    public void annotationOnlyMethod() {
    }

    public String stringOnlyMethod() {
        return "stringOnlyMethod is mentioned in this string literal";
    }

    void realUnusedMethod() {
    }
}
