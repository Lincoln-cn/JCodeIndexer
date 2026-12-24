package bench;

/** record 访问器与普通方法：访问器由 Java 生成，普通私有方法未被调用。 */
public record BenchRecord(int a, int b) {
    public int sum() {
        return a + b;
    }

    private int hiddenHelper() {
        return a;
    }
}
