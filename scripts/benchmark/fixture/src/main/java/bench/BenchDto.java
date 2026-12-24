package bench;

import lombok.Data;

/** Lombok 生成访问器：显式 getter/setter 是 Lombok 访问器形态，应归 framework_usage。 */
@Data
public class BenchDto {
    private String name;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    private String internalNote() {
        return "note";
    }
}
