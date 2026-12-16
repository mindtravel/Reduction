import com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge;
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes;
import com.mindtravel.reduction.runtime.config.AppSettings;
import com.mindtravel.reduction.platform.windows.WindowsCardExportKt;
import com.mindtravel.reduction.plugin.standard.cards.tools.CardBlocksTool;
import com.mindtravel.reduction.plugin.standard.cards.tools.CardExportResult;
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles;
import com.mindtravel.reduction.app.desktophost.host.DesktopCardLibrary;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionRemoteGoTo;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

/** Compile against the shipped lib directory. Run with the bundle JRE in an empty working directory. */
public class CardPackageCheck {
    private static final Color SAMPLE_COLOR = new Color(19, 214, 91);

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void checkPublic(String text) {
        require(text.contains("Package acceptance"), "Missing edited card text");
        require(!text.contains("author-only-note"), "Private card text exported");
        require(!text.contains("author-only-original.txt"), "Private original name exported");
    }

    private static byte[] samplePng() throws Exception {
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        var brush = image.createGraphics();
        try {
            brush.setColor(SAMPLE_COLOR);
            brush.fillRect(0, 0, 64, 64);
        } finally {
            brush.dispose();
        }
        var out = new ByteArrayOutputStream();
        require(ImageIO.write(image, "png", out), "Could not encode PNG fixture");
        return out.toByteArray();
    }

    private static void checkImage(BufferedImage image, String format) {
        require(image != null && image.getWidth() > 0 && image.getHeight() > 0, "Invalid " + format);
        for (int y = 0; y < image.getHeight(); y += 4) {
            for (int x = 0; x < image.getWidth(); x += 4) {
                var color = new Color(image.getRGB(x, y));
                if (Math.abs(color.getRed() - SAMPLE_COLOR.getRed()) < 12 &&
                        Math.abs(color.getGreen() - SAMPLE_COLOR.getGreen()) < 12 &&
                        Math.abs(color.getBlue() - SAMPLE_COLOR.getBlue()) < 12) return;
            }
        }
        throw new AssertionError("Original green image missing from " + format);
    }

    private static void checkMagic(Path file, String signature) throws Exception {
        byte[] expected = HexFormat.of().parseHex(signature);
        try (var stream = Files.newInputStream(file)) {
            require(Arrays.equals(expected, stream.readNBytes(expected.length)), "Wrong container signature: " + file);
        }
    }

    private static void checkMagic(byte[] bytes, String signature) {
        byte[] expected = HexFormat.of().parseHex(signature);
        require(Arrays.equals(expected, Arrays.copyOf(bytes, expected.length)), "Wrong container signature");
    }

    private static void checkMixedArchive(Path path, String format, Map<String, byte[]> originals) throws Exception {
        checkMagic(path, "504b0304");
        try (var zip = new ZipFile(path.toFile())) {
            var markdown = format.equals("markdown");
            String body;
            var links = new HashSet<String>();
            if (markdown) {
                body = readText(zip, "card.md");
                checkPublic(body);
                require(body.contains("sample.cpp") && body.contains("cpp_answer = 42") &&
                        body.contains("Edited") && body.contains("Audio sample"), "Archive lost source, chart or audio label");
            } else {
                require(zip.getEntry("card.html") == null, "ZIP must not contain the CARD source");
                var pdf = readBytes(zip, "card.pdf");
                checkMagic(pdf, "255044462d");
                body = pdfText(pdf);
                links.addAll(pdfLinks(pdf));
                checkPublic(body);
                require(body.contains("sample.cpp") && body.contains("cpp_answer = 42") &&
                        body.contains("Edited") && body.contains("Audio sample"), "Archive PDF lost source, chart or audio label");
            }
            var manifest = new JSONArray(readText(zip, "manifest.json"));
            require(manifest.length() == originals.size() && zip.size() == originals.size() + 2,
                    "Archive lost an original or included a private one");
            var found = new HashSet<String>();
            for (int i = 0; i < manifest.length(); i++) {
                var entry = manifest.getJSONObject(i);
                var name = entry.getString("name");
                var id = entry.getString("id");
                var originalPath = entry.getString("path");
                var bytes = originals.get(name);
                require(bytes != null && found.add(name) && id.matches("[0-9a-f]{32}") &&
                        originalPath.equals((markdown ? "assets/" : "attachments/") + id + "/" + name),
                        "Unexpected file or reference in archive: " + name);
                if (markdown) require(body.contains(originalPath), "Missing attachment link: " + name);
                else require(links.contains(originalPath), "Missing relative PDF attachment link: " + name + " in " + links);
                require(entry.getLong("size") == bytes.length &&
                        entry.getString("sha256").equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))),
                        "Incorrect original metadata: " + name);
                try (var input = zip.getInputStream(zip.getEntry(originalPath))) {
                    require(Arrays.equals(bytes, input.readAllBytes()), "Original changed: " + name);
                }
            }
        }
    }

    private static String readText(ZipFile zip, String path) throws Exception {
        return new String(readBytes(zip, path), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(ZipFile zip, String path) throws Exception {
        try (var input = zip.getInputStream(zip.getEntry(path))) {
            return input.readAllBytes();
        }
    }

    private static String pdfText(byte[] bytes) throws Exception {
        try (var pdf = Loader.loadPDF(bytes)) {
            return new PDFTextStripper().getText(pdf);
        }
    }

    private static Set<String> pdfLinks(byte[] bytes) throws Exception {
        var links = new HashSet<String>();
        try (var pdf = Loader.loadPDF(bytes)) {
            for (var page : pdf.getPages()) {
                for (var annotation : page.getAnnotations()) {
                    if (!(annotation instanceof PDAnnotationLink link)) continue;
                    // The exporter rewrites archive links as relative URIs; older packages used remote file actions.
                    if (link.getAction() instanceof PDActionRemoteGoTo remote) {
                        var file = remote.getFile();
                        if (file != null) links.add(file.getFile());
                    } else if (link.getAction() instanceof PDActionURI uri) {
                        var target = java.net.URI.create(uri.getURI());
                        if (target.getScheme() == null) links.add(java.net.URLDecoder.decode(target.getPath(), StandardCharsets.UTF_8));
                    }
                }
            }
        }
        return links;
    }

    private static void checkArchives(Path work, CardFiles files, com.mindtravel.reduction.plugin.standard.cards.CardRepository cards) throws Exception {
        var name = "Archive attachments";
        var source = "<!doctype html><html><body><p>Attachment package</p></body></html>";
        require(cards.save(name, source, null), "Could not create archive card");
        var first = "编号,说明\r\n001,\"带引号的\r\n第二行\"\r\n".getBytes(StandardCharsets.UTF_8);
        var second = "002".getBytes(StandardCharsets.UTF_8);
        var third = new byte[] {0, 1, 2, 3, -1};
        cards.attach(name, "清单.csv", "text/csv", new ByteArrayInputStream(first));
        cards.attach(name, "清单.csv", "text/csv", new ByteArrayInputStream(second));
        cards.attach(name, "原件.unknown", "application/octet-stream", new ByteArrayInputStream(third));
        var tool = files.tool(new AppSettings());
        for (var format : new String[] {"zip", "markdown"}) {
            var request = new JSONObject().put("action", "export").put("card", name).put("format", format);
            var artifact = exportedPath(tool.execute(request.toString()));
            require(artifact.startsWith(work) && artifact.toString().endsWith(".zip"), "Missing archive");
            try (var zip = new ZipFile(artifact.toFile())) {
                var manifest = new JSONArray(readText(zip, "manifest.json"));
                require(manifest.length() == 3, "Missing unreferenced original");
                var paths = new HashSet<String>();
                var expected = new HashSet<>(Arrays.asList(
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(first)),
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(second)),
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(third))));
                var prefix = "markdown".equals(format) ? "assets/" : "attachments/";
                var markdown = "markdown".equals(format);
                String body;
                var links = new HashSet<String>();
                if (markdown) {
                    body = readText(zip, "card.md");
                } else {
                    require(zip.getEntry("card.html") == null, "ZIP must not contain the CARD source");
                    var pdf = readBytes(zip, "card.pdf");
                    body = pdfText(pdf);
                    links.addAll(pdfLinks(pdf));
                }
                require(body.contains("Attachment package"), "Missing archive document");
                int lastLink = -1;
                for (int index = 0; index < manifest.length(); index++) {
                    var entry = manifest.getJSONObject(index);
                    var sha = entry.getString("sha256");
                    var path = entry.getString("path");
                    var original = entry.getString("name");
                    require(path.equals(prefix + entry.getString("id") + "/" + original) && paths.add(path), "Invalid archive path");
                    try (var input = zip.getInputStream(zip.getEntry(path))) {
                        var bytes = input.readAllBytes();
                        require(bytes.length == entry.getLong("size") &&
                                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(sha) &&
                                expected.remove(sha), "Archive did not preserve original bytes");
                    }
                    if (markdown) {
                        int link = body.indexOf(prefix + entry.getString("id") + "/");
                        require(link > lastLink, "Markdown attachment links are missing or out of order");
                        lastLink = link;
                    } else {
                        require(links.contains(path), "Missing relative PDF attachment link: " + path + " in " + links);
                    }
                }
                require(expected.isEmpty(), "Archive did not retain all originals");
            }
        }
    }

    private static void checkUnattachedMarkdown(Path work, CardFiles files,
            com.mindtravel.reduction.plugin.standard.cards.CardRepository cards) throws Exception {
        var name = "Unattached Markdown";
        var text = "This card carries no original files.";
        require(cards.save(name, "<html><body><p>" + text + "</p></body></html>", null),
                "Could not create unattached CARD");
        var request = new JSONObject().put("action", "export").put("card", name).put("format", "markdown");
        var path = exportedPath(files.tool(new AppSettings()).execute(request.toString()));
        require(path.startsWith(work) && path.getFileName().toString().endsWith(".md") &&
                Files.readString(path).contains(text), "Unattached Markdown did not publish a readable .md file");
    }

    private static Path export(CardFiles files, String card, String format) {
        var request = new JSONObject().put("action", "export").put("card", card).put("format", format);
        return exportedPath(files.tool(new AppSettings()).execute(request.toString()));
    }

    /** The public file must match a separately authored public baseline, including image pixels. */
    private static void checkPrivateJpg(Path work, CardFiles files,
            com.mindtravel.reduction.plugin.standard.cards.CardRepository cards) throws Exception {
        var name = "个人/Private JPG";
        var html = "<!doctype html><html><body><p>VISIBLE</p><card-private><p>CANARY</p></card-private></body></html>";
        require(cards.save(name, html, null) && cards.privateForSharing(name), "EJ01 missing private fixture");
        var copied = new java.util.ArrayList<Path>();
        var runtime = com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime.INSTANCE.getCompany();
        var type = com.mindtravel.reduction.runtime.platform.CardRuntime.class;
        var testRuntime = (com.mindtravel.reduction.runtime.platform.CardRuntime) java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
                    if (!method.getName().equals("copyCardExport")) return method.invoke(runtime, args);
                    require(Boolean.valueOf(copied.size() < 2).equals(args[1]), "EJ08 wrong file delivery policy");
                    copied.add(((java.io.File) args[0]).toPath());
                    return copied.size() != 2;
                });
        var target = work.resolve("private-exports");
        var cases = new JSONArray();
        var desktop = new CardFiles(testRuntime, cards, target.toFile());
        require(desktop.exportFromDesktop(name, "pdf", path -> { throw new AssertionError(); }) instanceof CardExportResult.Private, "EJ03");
        require(desktop.exportFromDesktop(name, "jpg", path -> false) instanceof CardExportResult.Cancelled, "EJ04");
        cases.put("Private").put("Cancelled");
        try {
            desktop.exportFromDesktop(name, "jpg", path -> {
                cards.save(name, html.replace("VISIBLE", "CHANGED"), null);
                return true;
            });
            throw new AssertionError("EJ06 consent survived edit");
        } catch (IllegalStateException expected) { require(expected.getMessage().contains("变化"), "EJ06"); }
        require(copied.isEmpty() && !Files.exists(target), "EJ04/EJ06 side effects");
        cases.put("Changed");
        cards.save(name, html, null);
        var confirmations = new java.util.ArrayList<String>();
        for (int i = 0; i < 2; i++) {
            var response = desktop.exportFromDesktop(name, "jpg", path -> confirmations.add(path));
            require(response instanceof CardExportResult.Saved saved && saved.getCopied() == (i == 0) && saved.getFile().toPath().equals(copied.get(i)), "EJ08/EJ09 " + response);
            require(copied.size() == i + 1 && confirmations.size() == i + 1 && name.equals(confirmations.get(i)), "EJ05");
            require(cards.privateForSharing(name) && cards.document(name).contains("CANARY"), "EJ07 changed source");
            require(Files.isRegularFile(copied.get(i)), "EJ07 missing published file");
            cases.put(((CardExportResult.Saved) response).getCopied() ? "Copied" : "FileOnly");
        }
        try {
            export(files, name, "jpg");
            throw new AssertionError("EJ03 consent leaked to card_files");
        } catch (IllegalArgumentException expected) { require(expected.getMessage().contains("私人"), "EJ03"); }
        cards.save("Public Twin", html.replace("<card-private><p>CANARY</p></card-private>", ""), null);
        var twin = desktop.exportFromDesktop("Public Twin", "jpg", path -> { throw new AssertionError("EJ02 unexpected prompt"); });
        require(twin instanceof CardExportResult.Saved saved && saved.getCopied() && copied.size() == 3 &&
                saved.getFile().toPath().equals(copied.get(2)), "EJ02 public desktop delivery");
        cases.put("PublicCopied");
        var baseline = ImageIO.read(copied.get(2).toFile());
        var jpg = copied.get(0);
        var actual = ImageIO.read(jpg.toFile());
        int w = baseline.getWidth(), h = baseline.getHeight();
        require(jpg.getFileName().toString().endsWith(".jpg") && actual.getWidth() == w && actual.getHeight() == h &&
                Arrays.equals(actual.getRGB(0,0,w,h,null,0,w), baseline.getRGB(0,0,w,h,null,0,w)), "EJ07 unredacted picture");
        // Exercise the actual WinForms formats and readback without writing to the user's clipboard.
        var script = WindowsCardExportKt.windowsExportData(jpg.toFile(), true) + WindowsCardExportKt.verifyWindowsExportData()
                + "\nif (!$image) { throw 'EJ08 no image' }\n$image.Dispose()";
        var command = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        var process = new ProcessBuilder(System.getenv("SystemRoot") + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
                "-NoProfile", "-NonInteractive", "-STA", "-EncodedCommand", command).inheritIO().start();
        require(process.waitFor() == 0, "EJ08 WinForms bitmap and file list");
        System.out.println("JPG receipts " + cases);
        System.out.println("PASS private JPG consent, redaction and delivery");
    }

    private static void checkPrivacyProjection(CardFiles files,
            com.mindtravel.reduction.plugin.standard.cards.CardRepository cards) throws Exception {
        var beginning = "<!doctype html><html><body><p>PUBLIC_PRIVACY_START</p><pre>data-card-privacy &lt;card-private&gt;example&lt;/card-private&gt;</pre>";
        var end = "<p>PUBLIC_PRIVACY_END</p></body></html>";
        var secret = "<card-private><p>PRIVATE_CANARY_743</p><table><tr><td>PRIVATE_TABLE_743</td></tr></table>"
                + "<card-private><p>NESTED_PRIVATE_743</p></card-private></card-private>";
        var author = beginning + secret + end;
        require(cards.save("Privacy author", author, null), "Could not create privacy fixture");
        require(cards.save("Privacy expected", beginning + end, null), "Could not create public baseline");
        for (String format : new String[] {"markdown", "pdf"}) {
            var artifact = export(files, "Privacy author", format);
            String text;
            if (format.equals("pdf")) {
                try (var pdf = Loader.loadPDF(artifact.toFile())) { text = new PDFTextStripper().getText(pdf); }
            } else text = Files.readString(artifact);
            require(text.contains("PUBLIC_PRIVACY_START") && text.contains("PUBLIC_PRIVACY_END") &&
                    text.contains("data-card-privacy") && !text.contains("PRIVATE_CANARY_743") &&
                    !text.contains("PRIVATE_TABLE_743") && !text.contains("NESTED_PRIVATE_743"),
                    "Privacy projection changed public text or exposed a private subtree in " + format);
        }
        var actual = ImageIO.read(export(files, "Privacy author", "png").toFile());
        var expected = ImageIO.read(export(files, "Privacy expected", "png").toFile());
        require(actual != null && expected != null && actual.getWidth() == expected.getWidth() &&
                actual.getHeight() == expected.getHeight(), "Private subtree changed public PNG dimensions");
        require(Arrays.equals(actual.getRGB(0, 0, actual.getWidth(), actual.getHeight(), null, 0, actual.getWidth()),
                expected.getRGB(0, 0, expected.getWidth(), expected.getHeight(), null, 0, expected.getWidth())),
                "Public PNG differs from the independent public-only baseline");
        require(cards.document("Privacy author").equals(author), "Privacy export changed the author card");
        System.out.println("PASS privacy projection Markdown, PDF text and exact PNG pixels");
    }

    /** A marker on the final segment proves that joining tall PNG tiles retained the tail. */
    private static void checkTallPng(CardFiles files,
            com.mindtravel.reduction.plugin.standard.cards.CardRepository cards) throws Exception {
        var tail = "<figure><svg width=\"64\" height=\"64\" viewBox=\"0 0 64 64\"><rect width=\"64\" height=\"64\" fill=\"#13d65b\"/></svg></figure>";
        var body = "<!doctype html><html><body>" + "<p>TALL_CARD_LINE</p>".repeat(320) + tail + "</body></html>";
        require(cards.save("Tall public card", body, null), "Could not create tall CARD");
        var image = ImageIO.read(export(files, "Tall public card", "png").toFile());
        require(image != null && image.getWidth() == 1000 && image.getHeight() > 8000, "Tall PNG was clipped or scaled");
        checkImage(image.getSubimage(0, image.getHeight() - 250, image.getWidth(), 250), "final PNG segment");
        System.out.println("PASS tall PNG joins all segments and preserves the final component");
    }

    private static Path exportedPath(String result) {
        try {
            return Path.of(new JSONArray("[" + result + "]").getString(0));
        } catch (org.json.JSONException error) {
            throw new IllegalStateException("Export did not return a quoted path: " + result, error);
        }
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 0 || (args.length == 3 && args[0].equals("--profile")),
                "Usage: CardPackageCheck [--profile <report.json> <warm-samples-per-format>]");
        Path report = args.length == 0 ? null : Path.of(args[1]).toAbsolutePath();
        int repetitions = report == null ? 1 : Integer.parseInt(args[2]);
        require(repetitions > 0, "Warm sample count must be positive");
        var work = Files.createTempDirectory("Reduction CARD ");
        try {
            verifyPackage(work, report, repetitions);
        } catch (Exception error) {
            // PowerShell keeps only the first stderr line; print the whole trace on stdout for the log.
            error.printStackTrace(System.out);
            throw error;
        } finally {
            removeScratch(work);
        }
    }

    private static void removeScratch(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        // A Windows junction can be both a directory and an "other" (reparse) entry.
        if (attributes.isDirectory() && !attributes.isOther() && !attributes.isSymbolicLink()) {
            try (var children = Files.newDirectoryStream(path)) {
                for (var child : children) removeScratch(child);
            }
        }
        // Stored originals are written read-only; Windows refuses to delete them until the flag is cleared.
        var dos = Files.getFileAttributeView(path, java.nio.file.attribute.DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (dos != null && !attributes.isSymbolicLink() && !attributes.isOther()) dos.setReadOnly(false);
        Files.delete(path);
    }

    private static void verifyPackage(Path work, Path report, int repetitions) throws Exception {
        var cards = DesktopCardLibrary.open(work.toFile());
        var files = new CardFiles(com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime.INSTANCE.getCompany(), cards, work.resolve("exports").toFile());
        var name = "Package check";
        var png = samplePng();
        var wave = Base64.getDecoder().decode("UklGRnQAAABXQVZFZm10IBAAAAABAAEAQB8AAEAfAAABAAgAZGF0YVAAAACAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgA==");
        var picture = cards.stageAttachment("sample.png", "image/png", png);
        var audio = cards.stageAttachment("sample.wav", "audio/wav", wave);
        var code = "int cpp_answer = 42;";
        var cpp = code.getBytes(StandardCharsets.UTF_8);
        var codeId = cards.stageAttachment("sample.cpp", "text/x-c++", cpp);
        var codeComponent = new JSONObject(CardComponentBridge.INSTANCE.prepare(new JSONObject()
                .put("attachment", new JSONObject().put("id", codeId).put("name", "sample.cpp")
                        .put("type", "text/x-c++").put("text", code)).toString())).getString("html");
        String source = "<!doctype html><html><body><p>Package acceptance</p>"
                + codeComponent
                + "<img data-attachment=\"media:" + picture + "\" alt=\"Green sample\">"
                + "<figure><audio data-attachment=\"media:" + audio + "\" controls></audio>"
                + "<figcaption>Audio sample</figcaption></figure>"
                + "<p><card-private>author-only-note</card-private></p></body></html>";
        require(cards.save(name, source, null), "Could not create card");
        cards.attach(name, "author-only-original.txt", "text/plain",
                new ByteArrayInputStream("unreferenced private original".getBytes(StandardCharsets.UTF_8)));
        var rows = new JSONArray().put(new JSONArray().put("Edited").put(7));
        var change = new JSONObject().put("type", "table").put("view", "bar").put("rows", rows);
        var components = new CardBlocksTool(cards);
        String revision = new JSONObject(components.execute(new JSONObject().put("card", name).toString())).getString("revision");
        components.execute(new JSONObject().put("card", name).put("revision", revision).put("change", change).toString());
        String edited = cards.document(name);
        require(edited.contains("data-chart=\"bar\"") && edited.contains("Edited"), "Table edit missing");
        String expense = "<!doctype html><html><head></head><body><table><caption>报销</caption>"
                + "<thead><tr><th>项目</th><th>金额</th></tr></thead>"
                + "<tbody><tr><td>打车</td><td>86</td></tr></tbody></table></body></html>";
        String expenseName = "CARD component check";
        require(cards.save(expenseName, expense, null), "Could not create the CARD component fixture");
        var componentRequest = new JSONObject().put("card", expenseName);
        var directory = new JSONObject(components.execute(componentRequest.toString()));
        String ref = directory.getJSONArray("blocks").getJSONObject(0).getString("ref");
        components.execute(componentRequest.put("revision", directory.getString("revision"))
                .put("change", new JSONObject().put("table", "报销").put("row", "打车")
                .put("column", "金额").put("text", "68")).toString());
        String updatedExpense = cards.document(expenseName);
        require(updatedExpense.equals(expense.replace(">86</td>", ">68</td>")), "Named CARD edit did not round-trip");
        try {
            components.execute(componentRequest.put("change", new JSONObject().put("ref", ref)
                    .put("cell", new JSONArray().put(1).put(2)).put("text", "99")).toString());
            throw new AssertionError("Stale CARD component reference accepted");
        } catch (com.mindtravel.reduction.runtime.loading.tool.ToolProblem expected) {
            require(expected.getCode().equals("version_conflict"), "Stale CARD reference was refused for another reason: " + expected.getCode());
            require(cards.document(expenseName).equals(updatedExpense), "Stale CARD operation changed the stored document");
        }

        var preview = files.preview(name, edited, 1, false);
        var bytes = Base64.getDecoder().decode(preview.getFirst().getBase64());
        require(preview.getSecond() >= 1 && ImageIO.read(new ByteArrayInputStream(bytes)).getWidth() > 0,
                "Preview did not return a PNG");
        System.out.println("PASS edit and preview");
        var tool = files.tool(new AppSettings());
        var formats = CardExportRoutes.INSTANCE.formats(CardExportRoutes.Host.WINDOWS);
        require(!formats.isEmpty(), "The desktop registry advertised no formats");
        var observations = new JSONArray();
        for (String fmt : formats) {
            var req = new JSONObject().put("action", "export").put("card", name).put("format", fmt);
            if (fmt.equals("html")) {
                // EH02 (docs/plugin/standard/cards/slide-editing.md): this fixture card has no slide deck, so
                // HTML export refuses. Exporting a deck is covered by SlideHtmlExportTest.
                try {
                    tool.execute(req.toString());
                    throw new AssertionError("HTML export accepted a card without a slide deck");
                } catch (IllegalArgumentException expected) {
                    require(String.valueOf(expected.getMessage()).contains("没有演示附件"), "HTML refusal lost its reason: " + expected.getMessage());
                }
                System.out.println("PASS refused html export without a slide deck");
                continue;
            }
            var first = new JSONObject();
            var samples = new JSONArray();
            for (int sample = 0; sample < (report == null ? 1 : repetitions + 3); sample++) {
                var start = System.nanoTime();
                var result = tool.execute(req.toString());
                var elapsed = (System.nanoTime() - start) / 1_000_000.0;
                var artifact = exportedPath(result);
                require(artifact.startsWith(work) && Files.size(artifact) > 0, "Missing " + fmt);
                verifyExport(fmt, artifact, png, wave, cpp);
                if (report != null && (sample == 0 || sample >= 3)) {
                    var timing = new JSONObject().put("elapsedMs", elapsed).put("bytes", Files.size(artifact));
                    if (sample == 0) first = timing;
                    else samples.put(timing);
                }
                if (sample == 0) System.out.println("PASS export " + fmt + " " + artifact);
            }
            if (report != null) observations.put(new JSONObject().put("format", fmt)
                    .put("first", first).put("warm", samples));
        }
        checkArchives(work, files, cards);
        checkUnattachedMarkdown(work, files, cards);
        checkPrivateJpg(work, files, cards);
        checkPrivacyProjection(files, cards);
        checkTallPng(files, cards);
        System.out.println("PASS shared ZIP and Markdown archives");
        System.out.println("PASS standalone Markdown without originals");
        if (report != null) {
            var profile = new JSONObject().put("schema", 1).put("unit", "ms")
                    .put("scope", "desktop CardFiles.tool execute; artifact validation outside the timed interval")
                    .put("java", System.getProperty("java.version")).put("os", System.getProperty("os.name"))
                    .put("architecture", System.getProperty("os.arch")).put("warmupPerFormat", 2)
                    .put("fixture", new JSONObject().put("sourceBytes", edited.getBytes(StandardCharsets.UTF_8).length)
                            .put("publicAttachmentBytes", png.length + wave.length + cpp.length))
                    .put("formats", observations);
            Files.writeString(report, profile.toString(2) + System.lineSeparator());
        }
    }

    private static void verifyExport(String fmt, Path artifact, byte[] png, byte[] wave, byte[] cpp) throws Exception {
        switch (fmt) {
            case "pdf" -> {
                checkMagic(artifact, "255044462d");
                try (var pdf = Loader.loadPDF(artifact.toFile())) {
                    var text = new PDFTextStripper().getText(pdf);
                    checkPublic(text);
                    require(text.contains("sample.cpp") && text.contains("cpp_answer = 42") &&
                            text.contains("Edited · 7") && text.contains("Audio sample"), "PDF lost source, chart or audio label");
                    checkImage(new PDFRenderer(pdf).renderImage(0), fmt);
                }
            }
            case "png", "jpg" -> {
                checkMagic(artifact, fmt.equals("png") ? "89504e470d0a1a0a" : "ffd8ff");
                checkImage(ImageIO.read(artifact.toFile()), fmt);
            }
            case "zip", "markdown" -> checkMixedArchive(artifact, fmt, Map.of("sample.png", png, "sample.wav", wave, "sample.cpp", cpp));
            default -> throw new AssertionError("Export covered by no artifact check: " + fmt);
        }
    }
}
