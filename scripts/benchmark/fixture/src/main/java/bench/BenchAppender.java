package bench;

/** 由 logback.xml 反射调用的 setter：setPattern 被 XML 配置，setNotInXml 没有被配置。 */
public class BenchAppender {
    private String pattern;

    public void setPattern(String pattern) {
        this.pattern = pattern;
    }

    public void setNotInXml(String value) {
        this.pattern = value;
    }
}
