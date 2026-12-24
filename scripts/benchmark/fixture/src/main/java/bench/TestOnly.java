package bench;

/** 只被 src/test 下的代码调用：生产零引用，应进 uncertain，不进 high。 */
public class TestOnly {
    public String onlyTested() {
        return "only-test";
    }
}
