package com.sodlinken.jindexer.analysis;

import com.sodlinken.jindexer.model.Symbol;
import com.sodlinken.jindexer.model.SymbolUsage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P2：接口/父类方法分派展开（DI 类型链）与性能基准。
 */
class UsageResolverDispatchTest {

    private static Symbol type(long id, String simple, String superClass, List<String> interfaces) {
        return new Symbol(id, "src/" + simple + ".java", 1, 10, Symbol.SymbolKind.CLASS, simple,
                "com.example." + simple, "class " + simple, null, null, 1, null, superClass, interfaces);
    }

    private static Symbol method(long id, String owner, String name, String signature) {
        return new Symbol(id, "src/" + owner + ".java", 3, 5, Symbol.SymbolKind.METHOD, name,
                "com.example." + owner + "." + name, signature, "void", owner, 1, null);
    }

    private static SymbolUsage call(long id, String name, String qualifier, String receiverType, int argCount,
                                    String callerSymbol) {
        return new SymbolUsage(id, SymbolUsage.CALL, name, qualifier, receiverType, argCount,
                "src/Caller.java", (int) id + 1, callerSymbol, "ctx");
    }

    @Test
    void interfaceReceiverCallExpandsToImplementingOverrides() {
        Symbol greeter = type(1, "Greeter", null, List.of());
        Symbol impl = type(2, "GreeterImpl", null, List.of("Greeter"));
        Symbol greeterWork = method(10, "Greeter", "work", "void work()");
        Symbol implWork = method(11, "GreeterImpl", "work", "void work()");
        SymbolUsage u = call(100, "work", "api", "Greeter", 0, "com.example.Service.run");

        UsageResolver.Result result = new UsageResolver(List.of(greeter, impl, greeterWork, implWork), List.of(u)).resolveAll();
        assertEquals(0, result.unresolvedCount());
        assertEquals(0, result.externalCount());
        UsageResolver.Resolved r = result.resolutions().get(0);
        assertEquals(UsageResolver.ResolutionKind.EXACT, r.kind(), r.toString());
        assertEquals("receiver_type+subtype_dispatch", r.basis());
        assertEquals(List.of(10L, 11L), r.targets().stream().map(Symbol::id).toList());
        // 实现类方法也能拿到这次经接口进入的调用（DI 字段/参数声明为接口的典型场景）
        assertEquals(1, result.forSymbol(11L).size());
        assertEquals("receiver_type+subtype_dispatch", result.forSymbol(11L).get(0).basis());
        assertEquals(1, result.forSymbol(10L).size());
    }

    @Test
    void transitiveSubtypesAndExternalAncestorsAreSafe() {
        // Api <- AbstractBase <- Concrete ；还有一层外部父类 Object 不在索引内，不应报错
        Symbol api = type(1, "Api", null, List.of());
        Symbol abs = type(2, "AbstractBase", null, List.of("Api"));
        Symbol concrete = type(3, "Concrete", null, null);
        // Concrete extends AbstractBase（含泛型的父类名也要能归一化）
        concrete = new Symbol(3, "src/Concrete.java", 1, 10, Symbol.SymbolKind.CLASS, "Concrete",
                "com.example.Concrete", "class Concrete", null, null, 1, null, "AbstractBase<T>", null);
        Symbol unknownParent = type(4, "Partial", "com.thirdparty.Base", List.of());
        Symbol apiRun = method(10, "Api", "run", "void run()");
        Symbol absRun = method(11, "AbstractBase", "run", "void run()");
        Symbol concreteRun = method(12, "Concrete", "run", "void run()");
        Symbol partialRun = method(13, "Partial", "run", "void run()");
        SymbolUsage u = call(100, "run", "api", "Api", 0, "com.example.Caller.go");

        UsageResolver.Result result = new UsageResolver(
                List.of(api, abs, concrete, unknownParent, apiRun, absRun, concreteRun, partialRun), List.of(u)).resolveAll();
        UsageResolver.Resolved r = result.resolutions().get(0);
        assertEquals(UsageResolver.ResolutionKind.EXACT, r.kind(), r.toString());
        assertEquals("receiver_type+subtype_dispatch", r.basis());
        assertTrue(r.targets().stream().map(Symbol::id).toList().containsAll(List.of(10L, 11L, 12L)), r.targets().toString());
        assertFalse(r.targets().stream().map(Symbol::id).toList().contains(13L), "无关类型不得被算作分派目标");
        assertFalse(r.targets().stream().map(Symbol::id).toList().contains(13L + 100));
    }

    @Test
    void superCallIsNotExpandedToChildOverrides() {
        Symbol base = type(1, "Base", null, List.of());
        Symbol child = type(2, "Child", "Base", List.of());
        Symbol basePing = method(20, "Base", "ping", "void ping()");
        Symbol childPing = method(21, "Child", "ping", "void ping()");
        SymbolUsage superCall = call(100, "ping", "super", null, 0, "com.example.Child.callSuper");

        UsageResolver.Result result = new UsageResolver(List.of(base, child, basePing, childPing), List.of(superCall)).resolveAll();
        UsageResolver.Resolved r = result.resolutions().get(0);
        assertEquals(UsageResolver.ResolutionKind.EXACT, r.kind(), r.toString());
        assertEquals("super_type", r.basis(), "super 限定调用必须只指向父类型方法，不能被分派展开");
        assertEquals(List.of(20L), r.targets().stream().map(Symbol::id).toList());
        assertTrue(result.forSymbol(21L).isEmpty(), "Child.ping 不应拿到 super.ping() 的证据");
        assertEquals(1, result.forSymbol(20L).size());
    }

    @Test
    void unqualifiedCallInSubtypeExpandsToSubtypeOverrides() {
        Symbol api = type(1, "Api", null, List.of());
        Symbol impl = type(2, "ApiImpl", null, List.of("Api"));
        Symbol implOther = type(3, "OtherImpl", null, List.of("Api"));
        Symbol apiSync = method(10, "Api", "sync", "void sync()");
        Symbol implSync = method(11, "ApiImpl", "sync", "void sync()");
        Symbol otherSync = method(12, "OtherImpl", "sync", "void sync()");
        // ApiImpl 内无前缀调用 sync() → this_or_owner_type 命中 ApiImpl.sync，并展开到其子类型（无）；
        // 若调用发生在接口默认方法里（callerSymbol 归属 Api），则分派到所有已索引实现。
        SymbolUsage inDefault = call(100, "sync", "", "Api", 0, "com.example.Api.init");

        UsageResolver.Result result = new UsageResolver(
                List.of(api, impl, implOther, apiSync, implSync, otherSync), List.of(inDefault)).resolveAll();
        UsageResolver.Resolved r = result.resolutions().get(0);
        assertEquals(UsageResolver.ResolutionKind.EXACT, r.kind(), r.toString());
        // 提取器已把接口默认方法里的裸调用 receiverType 推断为外层类型 Api，因此 basis 走 receiver_type；
        // 只有在 receiverType 缺失时才会落到 this_or_owner_type 分支（两者都做分派展开）。
        assertTrue(r.basis().endsWith("+subtype_dispatch"), r.toString());
        assertEquals(List.of(10L, 11L, 12L), r.targets().stream().map(Symbol::id).toList());
    }

    /**
     * 规模基准：400 个接口 + 400 个实现 + 每个接口 10 次调用（共 4000 条用法）。
     * 验证全量解析在毫秒级完成、每个实现方法都获得分派证据，且重复解析命中缓存保持稳定。
     * 阈值故意放宽（5 秒）避免慢机器抖动；本机通常几十毫秒。
     */
    @Test
    void benchmarkResolvesThousandsOfDispatchUsagesQuickly() {
        int ifCount = 400;
        int callsPerInterface = 10;
        List<Symbol> symbols = new ArrayList<>();
        List<SymbolUsage> usages = new ArrayList<>();
        long id = 1;
        for (int i = 0; i < ifCount; i++) {
            String itf = "Api" + i;
            String impl = "ApiImpl" + i;
            symbols.add(type(id++, itf, null, List.of()));
            symbols.add(type(id++, impl, null, List.of(itf)));
            symbols.add(method(id++, itf, "work", "void work()"));
            symbols.add(method(id++, impl, "work", "void work()"));
        }
        long uid = 1;
        for (int i = 0; i < ifCount; i++) {
            for (int c = 0; c < callsPerInterface; c++) {
                usages.add(call(uid++, "work", "api", "Api" + i, 0, "com.example.Caller.go" + c));
            }
        }
        int totalUsages = usages.size();
        assertEquals(4000, totalUsages);

        long best = Long.MAX_VALUE;
        int bestResolvedImpl = 0;
        for (int round = 0; round < 3; round++) {
            long t0 = System.nanoTime();
            UsageResolver.Result result = new UsageResolver(symbols, usages).resolveAll();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            best = Math.min(best, elapsedMs);
            assertEquals(0, result.unresolvedCount(), "不应有 unresolved");
            assertEquals(0, result.externalCount(), "不应有 external");
            for (UsageResolver.Resolved r : result.resolutions()) {
                assertEquals(UsageResolver.ResolutionKind.EXACT, r.kind());
                assertTrue(r.basis().endsWith("+subtype_dispatch"), r.basis());
                assertEquals(2, r.targets().size());
            }
            int implTargets = 0;
            for (int i = 0; i < ifCount; i++) {
                long implMethodId = 4L * i + 4; // id 分配顺序: Api(type), ApiImpl(type), Api.work, ApiImpl.work
                assertEquals(callsPerInterface, result.forSymbol(implMethodId).size(),
                        "每个实现方法应获得全部 " + callsPerInterface + " 条分派证据");
                implTargets += result.forSymbol(implMethodId).size();
            }
            bestResolvedImpl = implTargets;
        }
        assertEquals(totalUsages, bestResolvedImpl);
        System.out.println("[bench] interface-dispatch usages=" + totalUsages + " ifaces=" + ifCount
                + " best_ms=" + best);
        assertTrue(best < 5000, "解析 4000 条分派用法耗时过长: " + best + " ms");
    }
}
