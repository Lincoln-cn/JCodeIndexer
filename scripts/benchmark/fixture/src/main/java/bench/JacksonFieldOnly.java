package bench;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 仅字段上带 @JsonProperty：字段应归 framework_usage，不应进 high。 */
public class JacksonFieldOnly {
    @JsonProperty("alias")
    String aliasField;
}
