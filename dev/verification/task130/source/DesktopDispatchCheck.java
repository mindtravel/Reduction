import com.mindtravel.reduction.core.tool.AgentHarness;
import com.mindtravel.reduction.desktop.LocalShell;
import com.mindtravel.reduction.feature.chat.model.tools.*;
import com.mindtravel.reduction.hardware.pc.PcProfile;
import org.json.JSONObject;
import java.io.File;
import java.nio.file.Files;

public class DesktopDispatchCheck {
    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("task130-dispatch").toFile();
        File status = new File(dir, "status");
        Files.writeString(status.toPath(), "STATE running\n");
        String script = String.join("\n",
            "d='" + dir.getAbsolutePath() + "'",
            "case \"$1\" in",
            "  start) printf '%s\\n' \"$2\" \"$3\" \"$4\" > \"$d/started\"; echo 'RUN t1' ;;",
            "  status) cat \"$d/status\" ;;",
            "  stop) echo \"$3\" > \"$d/stopped\"; echo STOPPED ;;",
            "esac",
            "");
        AgentHarness harness = new AgentHarness(new LocalShell(), new PcProfile("host", 22, "user"),
            "sk-test_KEY-1", "deepseek-flash", java.util.Collections.emptyList(), () -> script);
        AgentRuns runs = new AgentRuns();
        RunAgentTool tool = new RunAgentTool(harness, runs, "/home/u/project", "/home/u/agents", true,
            java.util.Collections.emptyList(), new AgentWorkflow());

        String started = tool.execute(new JSONObject().put("action", "start").put("task", "大任务").toString());
        System.out.println("START -> " + started.replace("\n", "\\n"));
        String during = tool.execute(new JSONObject().put("action", "status").toString());
        System.out.println("STATUS(running) -> " + during.replace("\n", "\\n"));
        Files.writeString(status.toPath(), "STATE done 0\n{\"type\":\"text\",\"part\":{\"type\":\"text\",\"text\":\"做完了。\"}}\n");
        String done = tool.execute(new JSONObject().put("action", "status").toString());
        System.out.println("STATUS(done) -> " + done.replace("\n", "\\n"));

        String failing = "printf '%s\\n' 'harness：电脑上没有 bwrap，无法隔离运行'\n";
        AgentHarness bad = new AgentHarness(new LocalShell(), new PcProfile("host", 22, "user"),
            "sk-test_KEY-1", "deepseek-flash", java.util.Collections.emptyList(), () -> failing);
        RunAgentTool badTool = new RunAgentTool(bad, new AgentRuns(), "/home/u/project", "/home/u/agents", true,
            java.util.Collections.emptyList(), new AgentWorkflow());
        String refused = badTool.execute(new JSONObject().put("action", "start").put("task", "查资料").toString());
        System.out.println("START(failing launcher) -> " + refused.replace("\n", "\\n"));
    }
}
