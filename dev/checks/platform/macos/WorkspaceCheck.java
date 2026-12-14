import com.mindtravel.reduction.runtime.api.CancelSignal;
import com.mindtravel.reduction.runtime.platform.WorkspaceSandboxFactory;
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel;
import com.mindtravel.reduction.runtime.workspace.SandboxMount;
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.UUID;
import kotlin.Unit;
import org.json.JSONArray;
import org.json.JSONObject;

// 该检查读取隔离桌面服务生成的计划卡，并通过容器内的正式 CLI 核对结果。
class WorkspaceCheck {
    static String plan() {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:18780/bridge/readCard"))
            .header("X-Reduction", "1").header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(new JSONArray().put("计划").toString())).build();
        var response = HttpClient.newHttpClient().sendAsync(request, HttpResponse.BodyHandlers.ofString()).join();
        if (response.statusCode() != 200) throw new AssertionError(response.statusCode());
        return new JSONObject(response.body()).getString("result");
    }

    public static void main(String[] args) throws Exception {
        var docs = Path.of("docs/platform").toRealPath().toFile();
        var scratch = new File(System.getenv("TMPDIR"));
        var factory = ServiceLoader.load(WorkspaceSandboxFactory.class).findFirst().orElseThrow();
        var sandbox = factory.create(ignored -> { throw new AssertionError("macOS 不应调用 WSL"); },scratch);
        var policy = new SandboxPolicy(new File(sandbox.commandDirectory(docs)), List.of(), List.of(docs),
            List.of(new SandboxMount("/workspace",docs,false)), List.of(),scratch,Map.of(),30000,null,null);
        var result = sandbox.run(policy,List.of("cat","ios.md"),new CancelSignal(),null,()->Unit.INSTANCE);
        if (result.getExitCode()!=0 || !result.getStdout().equals(Files.readString(docs.toPath().resolve("ios.md"))))
            throw new AssertionError(result.getStderr());
        System.out.println("已从真实挂载目录读取文档");
        var cli = Files.readString(Path.of("plugin/tool/workspace/resources/card-cli/reduction"));
        var cards = new SandboxCardChannel(UUID.randomUUID().toString(),cli,frame -> {
            if (!frame.getJSONArray("argv").toList().equals(List.of("card","read","计划"))) throw new AssertionError();
            return new JSONObject().put("ok",true).put("text",plan());
        });
        var card = sandbox.run(policy,List.of("reduction","card","read","计划"),new CancelSignal(),cards,()->Unit.INSTANCE);
        var expected = plan();
        if (expected.isBlank() || card.getExitCode()!=0 || !card.getStdout().strip().equals(expected.strip()))
            throw new AssertionError(card.getStderr());
        System.out.println("已通过卡片通道读取并核对桌面计划卡");
    }
}
