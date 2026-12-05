using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Web.Script.Serialization;

public class WorkerSkillProbe {
    public static int Main(string[] args) {
        var receiptIndex = Array.IndexOf(args, "--output-last-message");
        if (receiptIndex < 0 || receiptIndex + 1 >= args.Length) return 2;
        var receipt = args[receiptIndex + 1];
        var catalog = Path.Combine(Path.GetDirectoryName(receipt), "skills.json");
        var prompt = new StreamReader(Console.OpenStandardInput(), Encoding.UTF8).ReadToEnd();
        if (!prompt.Contains(catalog)) return 3;
        var entries = new JavaScriptSerializer().Deserialize<Dictionary<string, Dictionary<string, string>>>(
            File.ReadAllText(catalog, Encoding.UTF8));
        var ledger = entries["reduction-ledger"];
        if (!ledger["body"].Contains("previousAttempt") || !ledger["reference"].StartsWith("skill/reduction-ledger@")) return 4;
        File.WriteAllText(receipt, "DONE\nfixture " + ledger["reference"], new UTF8Encoding(false));
        return 0;
    }
}
