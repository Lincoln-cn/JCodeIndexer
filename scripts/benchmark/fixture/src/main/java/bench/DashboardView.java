package bench;

/** void 但并非写入动词的方法：render 被生产调用，不应被当成“未调用的写路径”。 */
public class DashboardView {
    public String title() {
        return "dashboard";
    }

    public void render() {
    }
}
