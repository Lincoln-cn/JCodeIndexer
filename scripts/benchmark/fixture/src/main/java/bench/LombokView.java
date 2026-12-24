package bench;

import lombok.Data;

/** Lombok @Data：getValue 被生产调用、setValue 没有被直接调用（由框架生成/使用）。 */
@Data
public class LombokView {
    private String value;

    public String getValue() {
        return value;
    }

    public void setValue(String value) {
        this.value = value;
    }
}
