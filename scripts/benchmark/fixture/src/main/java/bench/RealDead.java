package bench;

/** 真正没有任何引用的类：其 private/package 方法与字段应进入 high 候选。 */
public class RealDead {
    private int unusedField;

    private void neverCalledPrivate() {
    }

    void neverCalledPackagePrivate() {
    }
}
