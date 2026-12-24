package bench;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 嵌套对象绑定：child 由 Spring Binder 绑定到 NestedChild，YAML 子键是合法绑定。 */
@ConfigurationProperties(prefix = "bench.nested")
public class NestedProps {
    private NestedChild child = new NestedChild();

    public NestedChild getChild() {
        return child;
    }

    public void setChild(NestedChild child) {
        this.child = child;
    }
}
