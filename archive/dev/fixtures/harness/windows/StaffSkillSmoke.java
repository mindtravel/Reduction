import com.mindtravel.reduction.runtime.permissions.AgentDirectory;
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentHarness;
import com.mindtravel.reduction.platform.windows.WindowsAgentLauncher;
import com.mindtravel.reduction.platform.windows.WindowsDesktopPlatform;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Exercise the packaged native launcher and read its persisted receipt after reopening it. */
public class StaffSkillSmoke {
    public static void main(String[] args) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            throw new AssertionError("Expected Windows JVM");
        }
        Path root = Path.of(args[0]).toRealPath();
        Path project = Files.createDirectories(root.resolve("project with spaces"));
        Path records = root.resolve("records");
        String id = "attempt-" + UUID.randomUUID();
        var platform = new WindowsDesktopPlatform();
        var launcher = new WindowsAgentLauncher(records.toFile(), platform);
        var grant = new AgentDirectory(project.toString(), false, true, "fixture");
        String attempt = launcher.start(AgentHarness.Agent.PLAN, project.toString(),
            "Read the packaged ledger skill", List.of(grant), id);
        if (!attempt.equals(id)) throw new AssertionError(attempt);
        Path run = records.resolve(id);
        long until = System.nanoTime() + 30_000_000_000L;
        while (!Files.isRegularFile(run.resolve("exit"))) {
            if (System.nanoTime() >= until) throw new AssertionError("Staff timeout " + run);
            Thread.sleep(100);
        }
        var restored = new WindowsAgentLauncher(records.toFile(), platform).progress(project.toString(), id);
        if (!restored.getCapturedReceipt() || !restored.getContent().startsWith("DONE\nfixture skill/") ||
                !Integer.valueOf(0).equals(restored.getExitCode())) {
            throw new AssertionError("Staff receipt " + restored.getContent() + ": " + restored.getDiagnostics());
        }
        System.out.println("Native Windows JVM / staff / skill catalog / reopened receipt passed");
    }
}
