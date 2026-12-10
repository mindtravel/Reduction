import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;
import org.junit.runner.*;
import org.junit.runner.notification.Failure;

/** Evidence for the isolated native Kotlin/JDBC check; verifies loaded production classes. */
public final class CoreJUnitRunner {
    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]);
        Path classes = Path.of(args[1]).toRealPath();
        Path coreClasses = Path.of(args[2]).toRealPath();
        int expectedTests = Integer.parseInt(args[3]);
        List<Class<?>> tests = new ArrayList<>();
        for (int i = 4; i < args.length; i++) tests.add(Class.forName(args[i]));
        List<Class<?>> inspected = new ArrayList<>(tests);
        for (String name : List.of(
            "com.mindtravel.reduction.plugin.harness.superagent.core.Engine",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Outbox",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Passes",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.StoreRead",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AgentDelivery",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.MasterAssessor",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SettingsPolicy",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.app.StoreSettings",
            "com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress",
            "com.mindtravel.reduction.data.storage.sqlite.ManagedSqliteDatabase",
            "com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase")) inspected.add(Class.forName(name));
        JSONObject origins = new JSONObject();
        for (Class<?> type : inspected) {
            Path origin = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
            Path expected = type.getName().startsWith("com.mindtravel.reduction.plugin.harness.superagent.core.") ? coreClasses : classes;
            if (!origin.equals(expected)) throw new IllegalStateException("Wrong module class origin: " + type.getName() + " at " + origin + ", expected " + expected);
            Path file = expected.resolve(type.getName().replace('.', '/') + ".class");
            origins.put(type.getName(), new JSONObject().put("directory", origin.toString())
                .put("sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))));
        }
        Result result = new JUnitCore().run(tests.toArray(Class<?>[]::new));
        JSONArray failures = new JSONArray();
        for (Failure failure : result.getFailures()) failures.put(new JSONObject()
            .put("test", failure.getTestHeader()).put("message", failure.getMessage()).put("trace", failure.getTrace()));
        boolean passed = result.wasSuccessful() && result.getIgnoreCount() == 0 && result.getRunCount() == expectedTests;
        JSONObject report = new JSONObject().put("passed", passed).put("runCount", result.getRunCount())
            .put("expectedTests", expectedTests).put("failures", failures).put("ignored", result.getIgnoreCount())
            .put("classOrigins", origins).put("javaVersion", System.getProperty("java.version"))
            .put("scope", "independently compiled Kotlin Core, application/JDBC SQLite and shared database contract; no Android or product integration claim");
        Files.writeString(output, report.toString(2));
        System.out.println("tests=" + result.getRunCount() + " failures=" + failures.length() + " ignored=" + result.getIgnoreCount());
        for (Failure failure : result.getFailures()) System.out.println(failure.getTrace());
        if (!passed) System.exit(1);
    }
}
