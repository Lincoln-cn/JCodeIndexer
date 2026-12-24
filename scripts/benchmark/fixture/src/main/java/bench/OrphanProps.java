package bench;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 真 bound_but_unread：token 已绑定，getter/setter 都没有生产调用。 */
@ConfigurationProperties(prefix = "bench.orphan-prop")
public class OrphanProps {
    private String token;

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token;
    }
}
