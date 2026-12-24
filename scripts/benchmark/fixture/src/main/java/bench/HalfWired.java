package bench;

/** 真半接线：读取路径被生产调用，写入路径从未被调用。 */
public class HalfWired {
    private String state;

    public String getState() {
        return state;
    }

    public void setState(String state) {
        this.state = state;
    }
}
