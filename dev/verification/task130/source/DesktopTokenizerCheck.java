import com.mindtravel.reduction.model.chat.DeepSeekTokenizer;
import kotlin.Unit;
import java.util.Arrays;

public class DesktopTokenizerCheck {
    public static void main(String[] args) {
        String[] texts = {
            "", "Hello!", "你好，Reduction", "API 费用 1234567890 元。",
            "e\u0301  👍🏽\n\n  北京大学生。", "<think>abc</think> <｜User｜>",
            "。!abc\t\u00a0カタカナかな龍𠮷", "银行行长说：重复重复重复。"
        };
        for (String text : texts) {
            int[] ids = DeepSeekTokenizer.INSTANCE.encode(text, () -> Unit.INSTANCE);
            System.out.println(text.replace("\n", "\\n") + " -> " + Arrays.toString(ids));
        }
    }
}
