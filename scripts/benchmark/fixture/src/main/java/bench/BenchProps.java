package bench;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 配置绑定：host 被读取；orphan 已绑定但从未被生产代码读取；
 * custom 是 Map，其子键 dynamic-key 由 Map 绑定消费。
 */
@ConfigurationProperties(prefix = "bench.props")
public class BenchProps {
    private String host;
    private String orphan;
    private Map<String, String> custom;

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public String getOrphan() {
        return orphan;
    }

    public void setOrphan(String orphan) {
        this.orphan = orphan;
    }

    public Map<String, String> getCustom() {
        return custom;
    }

    public void setCustom(Map<String, String> custom) {
        this.custom = custom;
    }
}
