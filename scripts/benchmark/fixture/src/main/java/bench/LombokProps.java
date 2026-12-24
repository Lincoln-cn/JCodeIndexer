package bench;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** @Data 生成的 equals/hashCode/toString 读取字段，不应报告 bound_but_unread。 */
@Data
@ConfigurationProperties(prefix = "bench.lombok")
public class LombokProps {
    private String token;

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }
}
