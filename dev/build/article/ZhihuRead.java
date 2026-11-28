import com.mindtravel.reduction.desktop.integrations.IntegrationConfig;
import com.mindtravel.reduction.desktop.integrations.ZhihuTool;
import com.mindtravel.reduction.desktop.DesktopCardLibrary;
import java.io.File;
import java.net.http.HttpClient;
import java.time.Duration;
import org.json.JSONObject;

/** Run with Java 17 and the desktop installDist lib directory on the classpath. */
class ZhihuRead {
    public static void main(String[] args) {
        if (args.length != 1 || !args[0].matches("https://zhuanlan\\.zhihu\\.com/p/[0-9]+")) {
            System.err.println("Expected https://zhuanlan.zhihu.com/p/<article number>");
            System.exit(2);
        }
        File home = new File(System.getProperty("user.home"));
        var config = new IntegrationConfig(new File(home, ".config/reduction/integrations.json"));
        var cards = DesktopCardLibrary.open(new File(home, ".local/share/reduction"));
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER).build();
        var tool = new ZhihuTool(config, cards, client);
        String result = tool.execute(new JSONObject().put("action", "read").put("url", args[0]).toString());
        if (!result.contains("\n" + args[0] + "\n\n")) {
            System.err.println(result);
            System.exit(1);
        }
        System.out.println(result);
    }
}
