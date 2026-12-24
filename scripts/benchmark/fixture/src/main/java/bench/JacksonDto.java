package bench;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;

/** Jackson 访问器：getValue/setValue 由 Jackson 调用；private internalHelper 是真死代码。 */
@JsonSerialize
public class JacksonDto {
    private String value;

    public String getValue() {
        return value;
    }

    public void setValue(String value) {
        this.value = value;
    }

    private String internalHelper() {
        return value;
    }
}
