package bench;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 基准样本入口：所有“在生产代码中被使用”的符号都从 hello() 的可达调用链进入。
 */
@RestController
public class App {
    /** 字段注入样本：Spring 通过反射写入，字段本身从不被 Java 代码直接读写。默认 include_fields=false 不列字段；--include-fields 时应归 framework_usage: injected_field，而不是候选。 */
    @Autowired
    private BenchProps injectedProps;

    @GetMapping("/bench")
    public String hello() {
        HalfWired halfWired = new HalfWired();
        String state = halfWired.getState();

        DashboardView view = new DashboardView();
        String title = view.title();

        LombokView lombokView = new LombokView();
        String lombokValue = lombokView.getValue();

        JacksonDto jacksonDto = new JacksonDto();
        String jacksonValue = jacksonDto.getValue();

        JacksonFieldOnly fieldOnly = new JacksonFieldOnly();
        String alias = fieldOnly.getClass().getSimpleName();

        BenchProps props = new BenchProps();
        String host = props.getHost();
        Map<String, String> custom = props.getCustom();

        NestedProps nested = new NestedProps();
        String nestedName = nested.getChild().getName();

        LombokProps lombokProps = new LombokProps();

        return state + title + lombokValue + jacksonValue + alias + host + custom + nestedName
            + lombokProps.getClass().getSimpleName();
    }
}
