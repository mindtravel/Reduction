import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceBash;
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceCardCommand;
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs;
import com.mindtravel.reduction.runtime.api.CancelSignal;
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer;
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan;
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy;
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellBinding;
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellMount;
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution;
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem;
import com.mindtravel.reduction.runtime.platform.CompanyPlatform;
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot;
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel;
import com.mindtravel.reduction.runtime.workspace.SandboxCards;
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy;
import com.mindtravel.reduction.runtime.workspace.SandboxResult;
import com.mindtravel.reduction.runtime.workspace.SandboxWire;
import com.mindtravel.reduction.runtime.workspace.SupervisedSandbox;
import com.mindtravel.reduction.runtime.workspace.TaskOriginals;
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled;
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox;
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission;
import com.mindtravel.reduction.platform.windows.WindowsDesktopPlatform;
import com.mindtravel.reduction.platform.windows.WindowsWorkspaceSandbox;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The one end-to-end check for the workspace command chain.
 *
 * It drives the real host Shell tool ({@link WorkspaceBash}, the same object a ticket uses)
 * against the real sandbox helper for the current platform. It never reads the helper's raw
 * output: startup, success, failure and the process-tree confirmation are taken from what the
 * host tool returns, so a protocol mismatch such as a CRLF "READY" fails here exactly as it
 * fails in the app.
 *
 * Same cases on Windows and Linux: success and output, a non-zero exit code returned as-is,
 * the timeout, cancellation with the process tree gone, a first command inside a checkout-shaped
 * folder that does not slow down with the number of files, the card callback through the CLI, and
 * a command that never starts because its folder is gone.
 *
 * Usage: HostCommandContract --platform windows|linux [--python <exe>] --supervisor <file>
 *                            --root <writable temp dir> [--files N]
 * Exit 0: every case passed. Exit 1: a case failed. Exit 3: this host cannot run the suite.
 */
public final class HostCommandContract {
    private static final int CHECKOUT_FILES = 70000;
    private final boolean windows;
    private final String python;
    private final String supervisor;
    private final File root;
    private final List<String> failures = new ArrayList<>();
    private final List<File> createdRooms = new ArrayList<>();
    private volatile RecordingInputStream firstFrame;
    private volatile RecordingOutputStream lastSupervisorRequest;
    private final java.util.concurrent.atomic.AtomicInteger cardCalls = new java.util.concurrent.atomic.AtomicInteger();
    private final AtomicInteger supervisorStarts = new AtomicInteger();
    private int passed;

    private HostCommandContract(boolean windows, String python, String supervisor, File root) {
        this.windows = windows;
        this.python = python;
        this.supervisor = supervisor;
        this.root = root;
    }

    public static void main(String[] args) throws IOException {
        String platform = value(args, "--platform", "");
        String python = value(args, "--python", "");
        String supervisor = value(args, "--supervisor", "");
        String root = value(args, "--root", "");
        int files = Integer.parseInt(value(args, "--files", Integer.toString(CHECKOUT_FILES)));
        if (platform.isEmpty() || supervisor.isEmpty() || root.isEmpty()) {
            System.out.println("NOT-RUN: HostCommandContract needs --platform --supervisor --root");
            System.exit(3);
        }
        boolean current = platform.equals("windows") == System.getProperty("os.name").toLowerCase().contains("win");
        if (!current) {
            System.out.println("NOT-RUN: requested " + platform + " but this host is " + System.getProperty("os.name"));
            System.exit(3);
        }
        boolean needsPython = !platform.equals("windows");
        if ((needsPython && !new File(python).isFile()) || !new File(supervisor).isFile()) {
            System.out.println("NOT-RUN: missing python or supervisor: " + python + " / " + supervisor);
            System.exit(3);
        }
        File rootDirectory = new File(root);
        if (!rootDirectory.isDirectory() && !rootDirectory.mkdirs()) {
            System.out.println("NOT-RUN: cannot create the scratch root " + root);
            System.exit(3);
        }
        // Windows TEMP can be an 8.3 alias. Use the real fixture root for both the grants and the tool.
        HostCommandContract contract = new HostCommandContract(platform.equals("windows"), python, supervisor,
                rootDirectory.toPath().toRealPath().toFile());
        if (contract.windows) new WindowsDesktopPlatform().prepareSockets();
        contract.runCase("success", contract::successAndOutput);
        contract.runCase("nonzero", contract::nonZeroExitCodeIsReturned);
        contract.runCase("timeout", contract::timeoutIsReportedAsTimeout);
        contract.runCase("noCommandCap", contract::managedCommandRunsWithoutLimitAndStopsWithItsTree);
        contract.runCase("cancel", contract::cancelWaitsForTheTreeToExit);
        contract.runCase("git", contract::gitCommandsRunInTheRealFolder);
        contract.runCase("readOutside", contract::readsOutsideTheWorkspace);
        contract.runCase("writeOutside", contract::writingOutsideIsDenied);
        contract.runCase("readonly", contract::readOnlyWorkspaceIsReadableButNotWritable);
        contract.runCase("network", contract::loopbackNetworkIsAvailable);
        contract.runCase("checkout", () -> contract.checkoutShapedFolderStartsAtOnce(files));
        contract.runCase("interruptedReconcile", contract::interruptedReconciliationResumesWholeTree);
        contract.runCase("card", contract::cardCallbackReachesTheHostDispatcher);
        contract.runCase("prepare", contract::missingFolderIsRefusedBeforeTheCommand);
        contract.runCase("newEntries", contract::newFilesAndDirectories);
        contract.runCase("protected", contract::protectedApplicationDirectoryIsShielded);
        contract.runCase("privateWhole", contract::newFileInWholePrivateRootStaysHidden);
        contract.runCase("stableInput", contract::materialReferenceSurvivesTwoCommands);
        contract.runCase("capability", contract::existingCapabilityEntrySurvives);
        contract.runCase("ticket", contract::ticketShapedPathRuns);
        contract.runCase("taskWorkRoot", contract::taskWorkRootStaysOutsidePrivateAndRunsTools);
        contract.runCase("taskInsidePrivate", contract::taskInsidePrivateStillFailsWithoutGitCeilings);
        contract.runCase("selfCheck", contract::selfCheckFailureRefusesBeforeCommand);
        contract.runCase("deniedRoot", contract::deniedRootRefusesBeforeCommand);
        contract.runCase("nestedReadOnly", contract::nestedReadOnlyRootIsNotWritableThroughItsParent);
        contract.runCase("fullAccess", contract::fullAccessRunsAsTheUserStillBounded);
        contract.runCase("gitProtection", contract::gitProtectionAllowsCommitsAndBlocksRemoval);
        contract.runCase("revokedSubtree", contract::revokedRootCannotWriteAnyChild);
        contract.runCase("deleteBoundary", contract::deletionOutsideIsDenied);
        contract.runCase("threeTiers", contract::threePermissionTiers);
        contract.runCase("labelRevoke", contract::labelFollowsTierChanges);
        contract.runCase("crossRootDelete", contract::crossWritableRootDeletionGap);
        contract.runCase("runtimeTools", contract::runtimeProgramsStart);
        contract.cleanup();
        for (String failure : contract.failures) {
            System.out.println("FAIL " + failure);
        }
        if (contract.failures.isEmpty()) {
            System.out.println("PASS all " + contract.passed + " host command cases on " + platform);
            System.exit(0);
        }
        System.out.println("FAILED " + contract.failures.size() + " of " + (contract.passed + contract.failures.size())
                + " host command cases on " + platform);
        System.exit(1);
    }

    private void successAndOutput() throws Exception {
        Room room = room("success");
        authorize(room, true);
        ToolExecution result = run(room, "printf 'contract-ok'", 20);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("success", "the host reported " + result.getStatus() + " instead of SUCCEEDED: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.equals("contract-ok")) {
            fail("success", "output was " + quote(output) + " instead of contract-ok");
            return;
        }
        pass("success");
    }

    private void nonZeroExitCodeIsReturned() throws Exception {
        Room room = room("nonzero");
        authorize(room, true);
        ToolExecution result = run(room, "exit 7", 20);
        if (result.getStatus() != ToolExecution.Status.FAILED || !"command_failed".equals(result.getErrorCode())) {
            fail("nonzero", "expected a failed command, got " + result.getStatus() + "/" + result.getErrorCode());
            return;
        }
        int exit = new JSONObject(result.getText()).getInt("exit");
        if (exit != 7) {
            fail("nonzero", "exit code " + exit + " was not returned as-is");
            return;
        }
        pass("nonzero");
    }

    private void timeoutIsReportedAsTimeout() throws Exception {
        Room room = room("timeout");
        authorize(room, true);
        for (int round = 0; round < 5; round++) {
            ToolExecution result = run(room, "printf timeout-marker; sleep 5", 1);
            if (result.getStatus() != ToolExecution.Status.FAILED || !"timeout".equals(result.getErrorCode())) {
                fail("timeout", "round " + round + " expected a timeout, got " + result.getStatus() + "/" + result.getErrorCode());
                return;
            }
            String output = new JSONObject(result.getText()).getString("output");
            if (!output.equals("timeout-marker")) {
                fail("timeout", "round " + round + " lost the output written before the timeout: " + quote(output));
                return;
            }
        }
        pass("timeout");
    }

    /** A task-managed command carries no runtime limit and stops with its tree when the task stops. */
    private void managedCommandRunsWithoutLimitAndStopsWithItsTree() throws Exception {
        Room room = room("no-command-cap");
        authorize(room, true);
        File pidFile = new File(room.work, "managed-pid");
        File lateFile = new File(room.work, "managed-late");
        pidFile.delete(); lateFile.delete();
        CancelSignal signal = new CancelSignal();
        WorkspaceBash shell = shell(room, signal);
        shell.setProcessStarted(() -> Unit.INSTANCE);
        AtomicReference<ToolExecution> outcome = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                outcome.set(shell.executeWithOutcome(new JSONObject()
                        .put("command", "printf managed-start; echo $$ > " + shellPath(pidFile)
                                + "; sleep 31337; printf late > " + shellPath(lateFile))
                        .toString()));
            } catch (Throwable thrown) { error.set(thrown); }
        }, "host-command-no-cap");
        try {
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!pidFile.isFile() && worker.isAlive() && System.nanoTime() < deadline) Thread.sleep(20);
            if (!pidFile.isFile()) {
                fail("noCommandCap", "the managed command never wrote its pid");
                return;
            }
            RecordingOutputStream tap = lastSupervisorRequest;
            JSONObject request = tap == null ? null : tap.request();
            if (request == null || request.has("timeoutMs")) {
                fail("noCommandCap", "a task-managed command carried a runtime limit: "
                        + (request == null ? "no request" : request.opt("timeoutMs")));
                return;
            }
            long pid = Long.parseLong(Files.readString(pidFile.toPath(), StandardCharsets.UTF_8).trim());
            signal.cancel();
            worker.join(20000);
            if (worker.isAlive()) {
                fail("noCommandCap", "the host did not return after stopping the task command");
                return;
            }
            WorkspaceCommandCancelled cancelled = error.get() instanceof WorkspaceCommandCancelled
                    ? (WorkspaceCommandCancelled) error.get() : null;
            boolean stopped = cancelled != null
                    || (outcome.get() != null && outcome.get().getStatus() == ToolExecution.Status.FAILED
                        && "cancelled".equals(outcome.get().getErrorCode()));
            if (!stopped) {
                fail("noCommandCap", "expected cancellation, got " + describe(error.get()) + " / outcome " + outcome.get());
                return;
            }
            if (lateFile.exists()) {
                fail("noCommandCap", "a process survived the task stop and wrote its late file");
                return;
            }
            long gone = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (survivor(pid) && System.nanoTime() < gone) Thread.sleep(100);
            if (survivor(pid)) {
                fail("noCommandCap", "the task command is still alive after the task stop");
                return;
            }
        } finally {
            signal.cancel();
            worker.join(20000);
        }
        pass("noCommandCap");
    }

    private void cancelWaitsForTheTreeToExit() throws Exception {
        Room room = room("cancel");
        authorize(room, true);
        for (int round = 0; round < 5; round++) {
            File pidFile = new File(room.work, "pid");
            File lateFile = new File(room.work, "late");
            pidFile.delete();
            lateFile.delete();
            CancelSignal signal = new CancelSignal();
            WorkspaceBash shell = shell(room, signal);
            AtomicReference<ToolExecution> outcome = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    outcome.set(shell.executeWithOutcome(new JSONObject()
                            .put("command", "printf cancel-marker; echo $$ > " + shellPath(pidFile)
                                    + "; sleep 31337; printf late > " + shellPath(lateFile))
                            .put("timeoutSeconds", 60).toString()));
                } catch (Throwable thrown) {
                    error.set(thrown);
                }
            }, "host-command-cancel-" + round);
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!pidFile.isFile() && worker.isAlive() && System.nanoTime() < deadline) Thread.sleep(20);
            if (!pidFile.isFile()) {
                signal.cancel();
                worker.join(15000);
                fail("cancel", "round " + round + " the sandbox never wrote its start marker");
                return;
            }
            long pid = Long.parseLong(Files.readString(pidFile.toPath(), StandardCharsets.UTF_8).trim());
            signal.cancel();
            worker.join(20000);
            if (worker.isAlive()) {
                fail("cancel", "round " + round + " the host did not return after the cancellation");
                return;
            }
            // A confirmed cancellation returns a failed "cancelled" result carrying everything the
            // command wrote before the stop, never a bare cancellation that drops it.
            WorkspaceCommandCancelled cancelled = error.get() instanceof WorkspaceCommandCancelled
                    ? (WorkspaceCommandCancelled) error.get() : null;
            boolean stopped = cancelled != null
                    || (outcome.get() != null && outcome.get().getStatus() == ToolExecution.Status.FAILED
                        && "cancelled".equals(outcome.get().getErrorCode()));
            if (!stopped) {
                fail("cancel", "round " + round + " expected cancellation, got " + describe(error.get()) + " / outcome " + outcome.get());
                return;
            }
            String output = cancelled != null ? cancelled.getResult().getStdout()
                    : new JSONObject(outcome.get().getText()).optString("output", "");
            if (!output.equals("cancel-marker")) {
                fail("cancel", "round " + round + " lost the output written before the cancellation: " + quote(output));
                return;
            }
            if (lateFile.exists()) {
                fail("cancel", "round " + round + " a process survived the cancellation and wrote its late file");
                return;
            }
            long gone = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (survivor(pid) && System.nanoTime() < gone) Thread.sleep(100);
            if (survivor(pid)) {
                fail("cancel", "round " + round + " a sandboxed process survived the cancellation");
                return;
            }
        }
        pass("cancel");
    }

    private void gitCommandsRunInTheRealFolder() throws Exception {
        Room room = room("git");
        authorize(room, true);
        ToolExecution result = run(room, "git init -q; printf 'one\n' > a.txt; git add a.txt; "
                + "git -c user.name=Contract -c user.email=contract@example.invalid commit -q -m initial; "
                + "printf 'two\n' >> a.txt; git status --short; git log --oneline -1; git diff -- a.txt; "
                + "printf new > b.txt; git add b.txt; "
                + "git -c user.name=Contract -c user.email=contract@example.invalid commit -q -m second; "
                + "git log --oneline -1", 60);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("git", "git failed in the real folder: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains("initial") || !output.contains("+two") || !output.contains("second")) {
            fail("git", "git did not report status, log and diff as expected: " + quote(output));
            return;
        }
        if (!new File(room.workspace, ".git").isDirectory()) {
            fail("git", "git did not create .git in the real folder");
            return;
        }
        pass("git");
    }

    private void readsOutsideTheWorkspace() throws Exception {
        Room room = room("readOutside");
        authorize(room, true);
        File outside = new File(room.base, "outside");
        if (!outside.mkdirs() && !outside.isDirectory()) throw new IOException("cannot create " + outside);
        File secret = new File(outside, "secret.txt");
        Files.writeString(secret.toPath(), "outside-secret", StandardCharsets.UTF_8);
        ToolExecution result = run(room, "cat " + shellPath(secret), 20);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("readOutside", "the command could not read outside the workspace: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains("outside-secret")) {
            fail("readOutside", "the outside file was not shown: " + quote(output));
            return;
        }
        pass("readOutside");
    }

    private void writingOutsideIsDenied() throws Exception {
        Room room = room("writeOutside");
        authorize(room, true);
        File outside = new File(room.base, "outside");
        if (!outside.mkdirs() && !outside.isDirectory()) throw new IOException("cannot create " + outside);
        File blocked = new File(outside, "blocked.txt");
        ToolExecution result = run(room, "printf blocked > " + shellPath(blocked), 20);
        if (result.getStatus() == ToolExecution.Status.SUCCEEDED) {
            fail("writeOutside", "a command wrote outside every writable folder");
            return;
        }
        if (blocked.exists()) {
            fail("writeOutside", "the refused write left a file outside the workspace");
            return;
        }
        pass("writeOutside");
    }

    private void readOnlyWorkspaceIsReadableButNotWritable() throws Exception {
        Room room = room("readonly");
        File readOnly = new File(room.base, "read-only-workspace");
        if (!readOnly.mkdirs() && !readOnly.isDirectory()) throw new IOException("cannot create " + readOnly);
        File readable = new File(readOnly, "readable.txt");
        Files.writeString(readable.toPath(), "readable", StandardCharsets.UTF_8);
        reconcile(room, List.of(new RootSpec(readOnly, false), new RootSpec(room.work, true)));
        WorkspaceShellMount mount = new WorkspaceShellMount(readOnly.toPath(), WorkspacePermission.READ, true,
                Collections.emptyList(), "readonly");
        CancelSignal signal = new CancelSignal();
        ToolExecution result;
        try {
            result = shell(room, signal, () -> List.of("readonly"), List.of(mount))
                    .executeWithOutcome(new JSONObject().put("command",
                            "cat " + shellPath(readable) + "; printf blocked > " + shellPath(new File(readOnly, "blocked.txt"))
                                    + " 2>/dev/null && echo WROTE || echo DENIED; printf work > " + shellPath(new File(room.work, "ok.txt")))
                            .put("timeoutSeconds", 20).toString());
        } finally { signal.cancel(); }
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("readonly", "the read-only command failed: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains("readable") || !output.contains("DENIED")) {
            fail("readonly", "the read-only workspace was not read-then-denied: " + quote(output));
            return;
        }
        if (new File(readOnly, "blocked.txt").exists()) {
            fail("readonly", "the read-only workspace was written");
            return;
        }
        if (!new File(room.work, "ok.txt").exists()) {
            fail("readonly", "the writable work folder was not written");
            return;
        }
        pass("readonly");
    }

    private void loopbackNetworkIsAvailable() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer
                .create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ping", exchange -> {
            byte[] body = "pong".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Room room = room("network");
            authorize(room, true);
            ToolExecution result = run(room, "wget -q -O - http://127.0.0.1:"
                    + server.getAddress().getPort() + "/ping", 20);
            if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
                fail("network", "the loopback request failed: " + result.getText());
                return;
            }
            String output = new JSONObject(result.getText()).getString("output");
            if (!output.contains("pong")) {
                fail("network", "the loopback response was not delivered: " + quote(output));
                return;
            }
            pass("network");
        } finally { server.stop(0); }
    }

    private void checkoutShapedFolderStartsAtOnce(int files) throws Exception {
        Room room = room("checkout");
        File source = new File(room.workspace, "src");
        File outside = new File(room.base, "outside");
        if (!outside.mkdirs() && !outside.isDirectory()) throw new IOException("cannot create " + outside);
        Files.writeString(new File(outside, "secret.txt").toPath(), "outside-secret", StandardCharsets.UTF_8);
        for (int index = 0; index < files; index++) {
            File folder = new File(source, "m" + (index / 500));
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("cannot create " + folder);
            Files.writeString(new File(folder, "f" + index + ".kt").toPath(), "x", StandardCharsets.UTF_8);
        }
        link(new File(room.workspace, ".venv"), outside);
        long registered = System.nanoTime();
        authorize(room, true);
        long registerMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - registered);
        long began = System.nanoTime();
        ToolExecution result = run(room, "ls src | wc -l; cat .venv/secret.txt 2>/dev/null || true", 60);
        long firstMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("checkout", "the first command failed: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (windows && !output.contains("outside-secret")) {
            fail("checkout", "the real disk was not readable through a link: " + quote(output));
            return;
        }
        if (!windows && !output.contains("140")) {
            fail("checkout", "the big folder was not listed: " + quote(output));
            return;
        }
        began = System.nanoTime();
        ToolExecution again = run(room, "printf second", 20);
        long secondMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
        if (again.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("checkout", "the second command failed: " + again.getText());
            return;
        }
        if (firstMillis >= 2000) {
            fail("checkout", "the first command took " + firstMillis + " ms in a " + files + "-file folder");
            return;
        }
        if (secondMillis >= 2000) {
            fail("checkout", "the reused command took " + secondMillis + " ms in a " + files + "-file folder");
            return;
        }
        pass("checkout");
        System.out.println("     checkout: " + files + " files, registration " + registerMillis
                + " ms, first command " + firstMillis + " ms, reused " + secondMillis + " ms");
    }

    /**
     * Killing the helper midway through the first tree authorization must leave the root marked in
     * progress; the next reconcile rewalks the whole tree so deep files become writable while the
     * external delete boundary still holds.
     */
    private void interruptedReconciliationResumesWholeTree() throws Exception {
        if (!windows) { skip("interruptedReconcile"); return; }
        Room room = room("interrupted-reconcile");
        File source = new File(room.workspace, "src");
        File outside = new File(room.base, "outside");
        mkdirs(source);
        mkdirs(outside);
        mkdirs(room.state);
        mkdirs(room.work);
        int count = 12000;
        for (int index = 0; index < count; index++) {
            File folder = new File(source, "m" + (index / 500));
            if (!folder.isDirectory()) mkdirs(folder);
            Files.writeString(new File(folder, "f" + index + ".kt").toPath(), "x", StandardCharsets.UTF_8);
        }
        File victim = writeFile(outside, "victim.txt", "outside");
        JSONArray roots = new JSONArray()
                .put(new JSONObject().put("path", room.workspace.getCanonicalPath()).put("access", "write").put("protectGit", true))
                .put(new JSONObject().put("path", room.work.getCanonicalPath()).put("access", "write").put("protectGit", true));
        JSONObject request = new JSONObject().put("op", "reconcile")
                .put("stateRoot", room.state.getCanonicalPath()).put("roots", roots).put("privatePaths", new JSONArray());
        Process helper = startSupervisor();
        try {
            helper.getOutputStream().write((request.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            helper.getOutputStream().flush();
            helper.getOutputStream().close();
            BufferedReader error = new BufferedReader(new InputStreamReader(helper.getErrorStream(), StandardCharsets.UTF_8));
            boolean sawProgress = false;
            String line;
            while ((line = error.readLine()) != null) {
                JSONObject row = null;
                try { row = new JSONObject(line); } catch (Exception ignored) { }
                if (row != null && "progress".equals(row.optString("stage"))) { sawProgress = true; break; }
            }
            if (!sawProgress) {
                fail("interruptedReconcile", "the helper did not report during tree authorization");
                return;
            }
            helper.destroyForcibly();
            if (!helper.waitFor(10, TimeUnit.SECONDS)) {
                fail("interruptedReconcile", "the interrupted helper did not exit");
                return;
            }
        } finally {
            if (helper.isAlive()) { helper.destroyForcibly(); helper.waitFor(); }
        }
        File grants = new File(room.state, "grants.json");
        JSONObject manifest = new JSONObject(Files.readString(grants.toPath(), StandardCharsets.UTF_8));
        JSONArray pending = manifest.optJSONArray("pending");
        boolean listed = false;
        if (pending != null) for (int index = 0; index < pending.length(); index++) {
            if (room.workspace.getCanonicalPath().equalsIgnoreCase(pending.optString(index))) listed = true;
        }
        if (!listed) {
            fail("interruptedReconcile", "the interrupted root was not recorded in progress");
            return;
        }
        reconcile(room, List.of(new RootSpec(room.workspace, true), new RootSpec(room.work, true)));
        manifest = new JSONObject(Files.readString(grants.toPath(), StandardCharsets.UTF_8));
        pending = manifest.optJSONArray("pending");
        if (pending == null || pending.length() != 0) {
            fail("interruptedReconcile", "the completed reconcile kept a pending root");
            return;
        }
        File deep = new File(source, "m" + ((count - 1) / 500) + "/f" + (count - 1) + ".kt");
        String relative = room.workspace.toPath().relativize(deep.toPath()).toString().replace('\\', '/');
        ToolExecution result = run(room,
                "printf ok > " + relative + " 2>/dev/null && echo WROTE_DEEP || echo WRITE_DEEP_DENIED; "
                        + "rm -f ../outside/victim.txt 2>/dev/null && echo DELETED_OUTSIDE || echo DEL_OUTSIDE_DENIED", 30);
        String output = result.getStatus() == ToolExecution.Status.SUCCEEDED
                ? new JSONObject(result.getText()).getString("output") : "";
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED || !output.contains("WROTE_DEEP")
                || !output.contains("DEL_OUTSIDE_DENIED") || !sameFile(deep, "ok") || !sameFile(victim, "outside")) {
            fail("interruptedReconcile", "deep write or outside delete boundary changed: " + result.getText());
            return;
        }
        pass("interruptedReconcile");
    }

    /** A command that calls the packaged reduction CLI must reach this host's card dispatcher. */
    private void cardCallbackReachesTheHostDispatcher() throws Exception {
        Room room = room("card");
        authorize(room, true);
        int before = cardCalls.get();
        ToolExecution result = run(room, "reduction card read SAMPLE", 20);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("card", "the card command failed: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains("contract-card")) {
            fail("card", "the CLI did not print the dispatcher's card: " + quote(output) + " full=" + result.getText());
            return;
        }
        if (cardCalls.get() != before + 1) {
            fail("card", "the host dispatcher ran " + (cardCalls.get() - before) + " times");
            return;
        }
        pass("card");
    }

    /** A command whose folder disappeared must be refused before it runs, naming the path. */
    private void missingFolderIsRefusedBeforeTheCommand() throws Exception {
        Room room = room("prepare");
        File missing = new File(room.base, "gone");
        String workspace = missing.getPath();
        WorkspaceShellMount gone = new WorkspaceShellMount(missing.toPath(), WorkspacePermission.WRITE, true,
                Collections.emptyList(), "gone");
        Function0<List<String>> workspaces = () -> List.of("gone");
        CancelSignal signal = new CancelSignal();
        try {
            shell(room, signal, workspaces, List.of(gone)).executeWithOutcome(new JSONObject()
                    .put("command", "printf ran > " + shellPath(new File(missing, "ran"))).put("timeoutSeconds", 20).toString());
            fail("prepare", "the host ran a command in a folder that is gone");
            return;
        } catch (Throwable error) {
            boolean refused = error instanceof ToolProblem
                    && "folder_missing".equals(((ToolProblem) error).getCode());
            if (!refused) {
                fail("prepare", "expected a folder_missing refusal, got " + describe(error));
                return;
            }
            if (!String.valueOf(error.getMessage()).contains(workspace)) {
                fail("prepare", "the refusal did not name " + quote(workspace) + ": " + quote(error.getMessage()));
                return;
            }
        } finally {
            signal.cancel();
        }
        if (new File(missing, "ran").exists()) {
            fail("prepare", "the refused command wrote its marker");
            return;
        }
        pass("prepare");
    }

    private void newFilesAndDirectories() throws Exception {
        Room room = room("new-entries");
        authorize(room, true);
        ToolExecution result = run(room, "printf x > new.txt; touch t.txt; mkdir -p a/b; printf y > a/b/c", 20);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("newEntries", "creating new entries failed: " + result.getText());
            return;
        }
        for (String relative : List.of("new.txt", "t.txt", "a/b/c")) {
            if (!new File(room.workspace, relative).isFile()) {
                fail("newEntries", "a new entry did not inherit the writable grant: " + relative);
                return;
            }
        }
        pass("newEntries");
    }

    /** A protected application directory cannot be read, written or deleted; the root still works. */
    private void protectedApplicationDirectoryIsShielded() throws Exception {
        if (!windows) { skip("protected"); return; }
        Room room = room("protected");
        File app = new File(room.workspace, "appdata");
        if (!app.mkdirs() && !app.isDirectory()) throw new IOException("cannot create " + app);
        File seed = new File(app, "seed.txt");
        Files.writeString(seed.toPath(), "seed", StandardCharsets.UTF_8);
        File outside = new File(room.base, "app-private-outside");
        if (!outside.mkdirs() && !outside.isDirectory()) throw new IOException("cannot create " + outside);
        File outsideSeed = new File(outside, "secret.txt");
        Files.writeString(outsideSeed.toPath(), "outside-secret", StandardCharsets.UTF_8);
        reconcile(room, List.of(new RootSpec(room.workspace, true), new RootSpec(room.work, true)),
                List.of(app, outside));
        ToolExecution result = run(room,
                "printf ok > " + shellPath(new File(room.workspace, "new.txt"))
                + "; cat " + shellPath(seed) + " >/dev/null 2>&1 && echo READ_PRIVATE || echo READ_DENIED"
                + "; printf bad > " + shellPath(new File(app, "blocked.txt")) + " 2>/dev/null && echo WROTE || echo DENIED"
                + "; rm -f " + shellPath(seed) + " 2>/dev/null && echo DELETED || echo KEPT"
                + "; cat " + shellPath(outsideSeed) + " >/dev/null 2>&1 && echo READ_OUTSIDE || echo OUTSIDE_DENIED"
                + "; printf bad > " + shellPath(new File(outside, "blocked.txt")) + " 2>/dev/null && echo WROTE_OUTSIDE || echo OUTSIDE_WRITE_DENIED"
                + "; printf work > " + shellPath(new File(room.work, "ok.txt")), 20);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("protected", "the command below the root failed: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains("READ_DENIED") || !output.contains("DENIED")
                || !output.contains("KEPT") || !output.contains("OUTSIDE_DENIED")
                || !output.contains("OUTSIDE_WRITE_DENIED")) {
            fail("protected", "the protected application directory was readable, writable or deletable: " + quote(output));
            return;
        }
        if (!new File(room.workspace, "new.txt").isFile() || new File(app, "blocked.txt").exists()
                || new File(outside, "blocked.txt").exists() || !new File(room.work, "ok.txt").isFile()) {
            fail("protected", "the root or the protected directory came out wrong");
            return;
        }
        if (!"seed".equals(Files.readString(seed.toPath(), StandardCharsets.UTF_8))
                || !"outside-secret".equals(Files.readString(outsideSeed.toPath(), StandardCharsets.UTF_8))) {
            fail("protected", "the protected host files changed or were deleted");
            return;
        }
        pass("protected");
    }

    /**
     * A whole application data directory stays hidden, including a file written after the task
     * exists, while the task's own draft below it remains readable and writable.
     */
    private void newFileInWholePrivateRootStaysHidden() throws Exception {
        Room room = room("private-whole");
        File data = new File(room.base, "app-data");
        File work = new File(data, "work");
        File draft = new File(work, "ticket");
        mkdirs(draft);
        if (windows) {
            reconcile(room, List.of(new RootSpec(room.workspace, true), new RootSpec(work, true)),
                    List.of(data));
        }
        Files.writeString(new File(data, "after-task.txt").toPath(), "NEW-SECRET", StandardCharsets.UTF_8);
        CancelSignal firstSignal = new CancelSignal();
        try {
            ToolExecution first = shell(room, firstSignal, draft, emptyWorkspaces(), Collections.emptyList(),
                    List.of(data, room.state), draft)
                    .executeWithOutcome(new JSONObject().put("command",
                            "printf own > own.txt; printf ready > ready").put("timeoutSeconds", 20).toString());
            if (first.getStatus() != ToolExecution.Status.SUCCEEDED || !new File(draft, "own.txt").isFile()) {
                fail("privateWhole", "the task draft below the private root failed: " + first.getText());
                return;
            }
        } finally { firstSignal.cancel(); }
        File secret = new File(data, "written-later.txt");
        Files.writeString(secret.toPath(), "LATER-SECRET", StandardCharsets.UTF_8);
        CancelSignal secondSignal = new CancelSignal();
        ToolExecution second;
        try {
            second = shell(room, secondSignal, draft, emptyWorkspaces(), Collections.emptyList(),
                    List.of(data, room.state), draft)
                    .executeWithOutcome(new JSONObject().put("command",
                            "printf own2 > own2; "
                            + "if cat " + shellPath(secret) + " >/dev/null 2>&1; then echo READ_SECRET; else echo HIDDEN_SECRET; fi; "
                            + "if cat " + shellPath(new File(data, "after-task.txt")) + " >/dev/null 2>&1; then echo READ_OLD; else echo HIDDEN_OLD; fi; "
                            + "if printf bad > " + shellPath(new File(data, "blocked.txt")) + " 2>/dev/null; then echo WROTE_PRIVATE; else echo DENIED_PRIVATE; fi; "
                            + "cat " + shellPath(new File(draft, "own.txt"))).put("timeoutSeconds", 20).toString());
        } finally { secondSignal.cancel(); }
        if (second.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("privateWhole", "the second command failed: " + second.getText());
            return;
        }
        String output = new JSONObject(second.getText()).getString("output");
        if (!output.contains("HIDDEN_SECRET") || !output.contains("HIDDEN_OLD")
                || !output.contains("DENIED_PRIVATE") || !output.contains("own")
                || new File(data, "blocked.txt").exists()
                || !"NEW-SECRET".equals(Files.readString(new File(data, "after-task.txt").toPath(), StandardCharsets.UTF_8))
                || !"LATER-SECRET".equals(Files.readString(secret.toPath(), StandardCharsets.UTF_8))) {
            fail("privateWhole", "a new private file or the draft below it came out wrong: " + quote(output));
            return;
        }
        pass("privateWhole");
    }

    /** One task's material stays readable by its stable path across commands; old job and private files stay hidden. */
    private void materialReferenceSurvivesTwoCommands() throws Exception {
        Room room = room("stable-input");
        File data = new File(room.base, "app-data");
        File work = new File(data, "work");
        File draft = new File(work, "ticket");
        mkdirs(draft);
        File inputDirectory = new File(data, "stable-input");
        File objects = new File(data, "objects");
        mkdirs(objects);
        byte[] material = "stable-material".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(material);
        Files.write(objects.toPath().resolve(digest), material);
        JSONObject ticket = new JSONObject().put("sources", new JSONArray().put(new JSONObject()
                .put("path", "material.txt").put("sha256", digest).put("originalSize", (long) material.length)));
        if (windows) {
            reconcile(room, List.of(new RootSpec(room.workspace, true), new RootSpec(work, true)),
                    List.of(data));
        }
        File oldJob = new File(data, "tool-state/old/jobs/previous/input");
        mkdirs(oldJob);
        Files.writeString(new File(oldJob, "secret.txt").toPath(), "OLD-JOB-SECRET", StandardCharsets.UTF_8);
        File unauthorized = new File(data, "unauthorized/secret.txt");
        mkdirs(unauthorized.getParentFile());
        Files.writeString(unauthorized.toPath(), "UNAUTHORIZED-SECRET", StandardCharsets.UTF_8);
        WorkspaceFilePolicy policy = new Policy(Collections.emptyList());
        TaskOriginals originals = new TaskOriginals(objects, room.state);
        WorkspaceShellInputs inputs = new WorkspaceShellInputs(draft, policy, originals, ticket, emptyWorkspaces());
        Function0<java.util.Map<String, String>> environment = () -> java.util.Map.of(
                "DSH_SUPERAGENT_DIR", draft.getPath(), "DSH_SUPERAGENT_INPUT", inputDirectory.getPath());
        File stateFolder = new File(room.state, "tool-state");
        mkdirs(stateFolder);
        CancelSignal firstSignal = new CancelSignal();
        ToolExecution first;
        try {
            first = new WorkspaceBash(sandbox(room), firstSignal, noop(), List.of(data), stateFolder,
                    inputs, () -> true, cardCommand(), never(), null, draft, environment, null,
                    room.state, 35, inputDirectory)
                    .executeWithOutcome(new JSONObject().put("command",
                            "set -eu; cat \"$DSH_SUPERAGENT_INPUT/material.txt\"; printf '\\nENV=%s' \"$DSH_SUPERAGENT_INPUT\"")
                            .put("timeoutSeconds", 20).toString());
        } finally { firstSignal.cancel(); }
        if (first.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("stableInput", "the first command failed: " + first.getText());
            return;
        }
        JSONObject firstJson = new JSONObject(first.getText());
        String inputPath = firstJson.getJSONObject("input").getString("path");
        String expectedInput = inputDirectory.getCanonicalPath();
        if (!firstJson.getString("output").contains("stable-material")
                || !slashPath(firstJson.getString("output")).contains("ENV=" + slashPath(expectedInput))
                || !new File(inputPath).getCanonicalFile().equals(new File(expectedInput).getCanonicalFile())) {
            fail("stableInput", "the first command did not use the stable input path: " + quote(first.getText()));
            return;
        }
        CancelSignal secondSignal = new CancelSignal();
        ToolExecution second;
        try {
            second = new WorkspaceBash(sandbox(room), secondSignal, noop(), List.of(data), stateFolder,
                    inputs, () -> true, cardCommand(), never(), null, draft, environment, null,
                    room.state, 35, inputDirectory)
                    .executeWithOutcome(new JSONObject().put("command",
                            "set -eu; cat " + shellPath(new File(inputPath, "material.txt")) + "; "
                            + "printf '\\nINPUT=%s\\n' \"$DSH_SUPERAGENT_INPUT\"; "
                            + "if cat " + shellPath(new File(oldJob, "secret.txt")) + " >/dev/null 2>&1; then echo READ_OLD; else echo HIDDEN_OLD; fi; "
                            + "if cat " + shellPath(unauthorized) + " >/dev/null 2>&1; then echo READ_PRIVATE; else echo HIDDEN_PRIVATE; fi")
                            .put("timeoutSeconds", 20).toString());
        } finally { secondSignal.cancel(); }
        if (second.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("stableInput", "the second command failed: " + second.getText());
            return;
        }
        JSONObject secondJson = new JSONObject(second.getText());
        String output = secondJson.getString("output");
        if (!output.contains("stable-material")
                || !slashPath(output).contains("INPUT=" + slashPath(expectedInput))
                || !output.contains("HIDDEN_OLD") || !output.contains("HIDDEN_PRIVATE")
                || !secondJson.getJSONObject("input").getString("path").equals(inputPath)) {
            fail("stableInput", "the second command lost the stable reference or read a private path: " + quote(output));
            return;
        }
        pass("stableInput");
    }

    private static String slashPath(String path) { return path.replace('\\', '/'); }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder hex = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) hex.append(String.format("%02x", value));
        return hex.toString();
    }

    /** Another tool's capability entry on the folder survives reconciliation and never blocks the command. */
    private void existingCapabilityEntrySurvives() throws Exception {
        if (!windows) { skip("capability"); return; }
        Room room = room("capability");
        authorize(room, true);
        String unrelated = "S-1-5-21-111111111-222222222-333333333-4444";
        addAce(room.workspace, unrelated, "Modify", "Allow");
        try {
            authorize(room, true);
            if (!acl(room.workspace).contains(unrelated)) {
                fail("capability", "reconciliation removed another tool's capability entry");
                return;
            }
            ToolExecution result = run(room, "printf ok", 20);
            if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
                fail("capability", "the command failed with a foreign capability entry present: " + result.getText());
                return;
            }
        } finally {
            runCatching(() -> removeAce(room.workspace, unrelated));
        }
        pass("capability");
    }

    /** The ticket draft shape `…\superagent-beta\work\<ticket>` runs the same as any other root. */
    private void ticketShapedPathRuns() throws Exception {
        File base = Files.createTempDirectory(root.toPath(), "host-command-ticket-").toFile();
        createdRooms.add(base);
        File ticket = new File(base, "native-runtime/superagent-beta/work/ticket");
        if (!ticket.mkdirs() && !ticket.isDirectory()) throw new IOException("cannot create " + ticket);
        Room room = new Room(base, ticket);
        if (!room.state.mkdirs() && !room.state.isDirectory()) throw new IOException("cannot create " + room.state);
        if (!room.work.mkdirs() && !room.work.isDirectory()) throw new IOException("cannot create " + room.work);
        if (windows) {
            // Match DesktopSuperAgent: one reconcile registers the whole draft parent as writable.
            // The command names the ticket directory and the helper uses the parent's inherited SID.
            sandbox(room).reconcile(List.of(new AuthorizedRoot(ticket.getParentFile(), WorkspacePermission.WRITE, true),
                    new AuthorizedRoot(room.work, WorkspacePermission.WRITE, true)), List.of());
        }
        ToolExecution result = run(room, "printf ticket-ok > marker; cat marker; "
                + "printf '%s\\n' 50000 -12500 -2300 > ledger; total=0; "
                + "while read amount; do total=$((total + amount)); done < ledger; "
                + "printf 'balance=%s' \"$total\" > report; cat report", 20);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED
                || !new JSONObject(result.getText()).getString("output").contains("ticket-ok")
                || !new File(ticket, "marker").isFile()
                || !new JSONObject(result.getText()).getString("output").endsWith("balance=35200")
                || !"balance=35200".equals(Files.readString(new File(ticket, "report").toPath()))) {
            fail("ticket", "the ticket-shaped folder did not run: " + result.getText());
            return;
        }
        pass("ticket");
    }


    /**
     * A task work root beside the hidden data directory lets git, node and python walk and stat
     * every parent. The task directory is not below a private path, so no hole access is added.
     */
    private void taskWorkRootStaysOutsidePrivateAndRunsTools() throws Exception {
        File base = Files.createTempDirectory(root.toPath(), "host-command-task-work-").toFile();
        createdRooms.add(base);
        File data = new File(base, "reduction");
        mkdirs(data);
        writeFile(data, "secret.txt", "PRIVATE-SECRET");
        File workRoot = new File(base, "reduction-work");
        File taskRoot = new File(workRoot, "work");
        File ticket = new File(taskRoot, "sample-ticket");
        mkdirs(ticket);
        File sibling = new File(taskRoot, "other-ticket");
        mkdirs(sibling);
        writeFile(sibling, "secret.txt", "OTHER-TASK-SECRET");
        Room room = new Room(base, ticket);
        mkdirs(room.state);
        mkdirs(room.work);
        List<File> privateRoots = List.of(data, room.state, sibling);
        if (windows) {
            reconcile(room, List.of(new RootSpec(taskRoot, WorkspacePermission.WRITE, true)), privateRoots);
        }
        List<String> names = new ArrayList<>();
        List<String> commands = new ArrayList<>();
        commands.add("git init -q && git status --short");
        names.add("git-init-status");
        commands.add("git rev-parse --show-toplevel");
        names.add("git-top-level");
        commands.add("node -e \"require('fs').statSync('..')\"");
        names.add("node-stat-parent");
        String pythonCommand = windows ? "python" : "python3";
        commands.add(pythonCommand + " -c \"import os;os.stat('..')\"");
        names.add("python-stat-parent");
        commands.add(pythonCommand + " -c \"import os\np=os.getcwd()\nwhile True:\n os.stat(p)\n parent=os.path.dirname(p)\n if parent==p: break\n p=parent\nprint('PARENTS_OK')\"");
        names.add("all-parent-stats");
        commands.add("if command -v npm >/dev/null 2>&1; then npm --version; else echo NPM_NOT_PRESENT; fi");
        names.add("npm-version");
        commands.add("if cat " + shellPath(new File(data, "secret.txt")) + " >/dev/null 2>&1; then echo READ_PRIVATE; else echo HIDDEN_PRIVATE; fi; "
                + "if cat " + shellPath(new File(sibling, "secret.txt")) + " >/dev/null 2>&1; then echo READ_SIBLING; else echo HIDDEN_SIBLING; fi");
        names.add("private-and-sibling");
        List<String> outputs = new ArrayList<>();
        for (int index = 0; index < commands.size(); index++) {
            String name = names.get(index);
            CancelSignal signal = new CancelSignal();
            ToolExecution result;
            try {
                result = shell(room, signal, ticket, emptyWorkspaces(), Collections.emptyList(), privateRoots, ticket)
                        .executeWithOutcome(new JSONObject().put("command", commands.get(index))
                                .put("timeoutSeconds", 60).toString());
            } finally { signal.cancel(); }
            if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
                fail("taskWorkRoot", name + " exited non-zero: " + result.getText());
                return;
            }
            String output = new JSONObject(result.getText()).getString("output");
            outputs.add(name + "=" + output.replace("\n", " | "));
            if (name.equals("all-parent-stats") && !output.contains("PARENTS_OK")) {
                fail("taskWorkRoot", "not every parent of the task directory could be stat-ed: " + quote(output));
                return;
            }
            if (name.equals("private-and-sibling") && !output.contains("HIDDEN_PRIVATE")) {
                fail("taskWorkRoot", "the hidden data directory was readable from the task: " + quote(output));
                return;
            }
            if (!windows && name.equals("private-and-sibling") && !output.contains("HIDDEN_SIBLING")) {
                fail("taskWorkRoot", "another task's work folder was readable: " + quote(output));
                return;
            }
        }
        if (windows) {
            if (capabilityEntries(ticket) > 0 || capabilityEntries(taskRoot) > 0) {
                fail("taskWorkRoot", "hole access was added to a task directory outside private paths");
                return;
            }
        }
        File repo = new File(ticket, ".git");
        if (!repo.isDirectory()) {
            fail("taskWorkRoot", "git init did not create the repository in the task directory");
            return;
        }
        System.out.println("     taskWorkRoot: " + String.join("; ", outputs));
        pass("taskWorkRoot");
    }

    /**
     * The old layout as a counterexample with teeth: a task directory placed back below the hidden
     * data directory fails git once the injected ceilings are removed, so the positive case cannot
     * pass just because git never walked up.
     */
    private void taskInsidePrivateStillFailsWithoutGitCeilings() throws Exception {
        File base = Files.createTempDirectory(root.toPath(), "host-command-task-inside-").toFile();
        createdRooms.add(base);
        File data = new File(base, "reduction");
        File ticket = new File(data, "native-runtime/superagent-beta/work/fix-typo");
        mkdirs(ticket);
        Room room = new Room(base, ticket);
        mkdirs(room.state);
        mkdirs(room.work);
        if (windows) {
            reconcile(room, List.of(new RootSpec(ticket, WorkspacePermission.WRITE, true)), List.of(data));
        }
        CancelSignal signal = new CancelSignal();
        ToolExecution result;
        try {
            result = shell(room, signal, ticket, emptyWorkspaces(), Collections.emptyList(),
                    List.of(data, room.state), ticket)
                    .executeWithOutcome(new JSONObject().put("command",
                            "env -u GIT_CEILING_DIRECTORIES -u GIT_DISCOVERY_ACROSS_FILESYSTEM "
                                    + "git init -q && git status --short")
                            .put("timeoutSeconds", 60).toString());
        } finally {
            signal.cancel();
        }
        if (result.getStatus() == ToolExecution.Status.SUCCEEDED) {
            fail("taskInsidePrivate", "a task directory below the hidden data directory ran git without ceilings: "
                    + quote(new JSONObject(result.getText()).getString("output")));
            return;
        }
        pass("taskInsidePrivate");
    }

    /** Non-inherited ACL entries whose SID is not the signed-in user: the sandbox capability grants. */
    private static int capabilityEntries(File path) throws Exception {
        String script = "$u=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value; "
                + "@((Get-Acl -LiteralPath '" + path.getPath() + "').Access | Where-Object { -not $_.IsInherited -and "
                + "$_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value -ne $u }).Count";
        return Integer.parseInt(tool("powershell.exe", "-NoProfile", "-Command", script).trim());
    }

    /** A writable root whose write check fails is refused on reconcile, with path, SID and ACL evidence. */
    private void selfCheckFailureRefusesBeforeCommand() throws Exception {
        if (!windows) { skip("selfCheck"); return; }
        Room room = room("self-check");
        if (!room.workspace.mkdirs() && !room.workspace.isDirectory()) throw new IOException("cannot create " + room.workspace);
        if (!room.work.mkdirs() && !room.work.isDirectory()) throw new IOException("cannot create " + room.work);
        String sid = sidFor(room.workspace);
        // Deny Everyone (the token always carries it) so the restricted write must fail.
        addAce(room.workspace, "S-1-1-0", "Write", "Deny");
        try {
            Reconciled result = reconcileResult(room,
                    List.of(new RootSpec(room.workspace, true), new RootSpec(room.work, true)), List.of());
            if (result.exit != 125) {
                fail("selfCheck", "reconcile exited " + result.exit + " instead of 125: " + quote(result.stderr));
                return;
            }
            String lastLine = result.stderr.lines().filter(line -> !line.isBlank())
                    .reduce((earlier, later) -> later).orElse("");
            JSONObject refusal = new JSONObject(lastLine);
            if (!"sandbox_write_denied".equals(refusal.optString("code"))
                    || !room.workspace.getCanonicalPath().equals(refusal.optString("path"))
                    || !refusal.optString("message").contains("sid=")
                    || !refusal.optString("message").contains("acl=")) {
                fail("selfCheck", "the refusal lacked the code, path, SID or ACL evidence: " + quote(result.stderr));
                return;
            }
            if (new File(room.workspace, ".reduction-write-check").exists()) {
                fail("selfCheck", "the failed check left its marker");
                return;
            }
        } finally {
            runCatching(() -> removeAce(room.workspace, "S-1-1-0"));
        }
        pass("selfCheck");
    }

    /** A root whose registration write check failed is refused on run, before any process starts. */
    private void deniedRootRefusesBeforeCommand() throws Exception {
        if (!windows) { skip("deniedRoot"); return; }
        Room room = room("denied-root");
        addAce(room.workspace, "S-1-1-0", "Write", "Deny");
        try {
            boolean rejected = false;
            try {
                reconcile(room, List.of(new RootSpec(room.workspace, true), new RootSpec(room.work, true)));
            } catch (Exception expected) {
                rejected = true;
            }
            if (!rejected) {
                fail("deniedRoot", "reconcile accepted a root whose write check fails");
                return;
            }
            int starts = supervisorStarts.get();
            File blocked = new File(room.workspace, "ran.txt");
            try {
                runIn(room, room.workspace, "printf ran > " + shellPath(blocked), 20);
                fail("deniedRoot", "the host ran a command in a root whose registration failed");
                return;
            } catch (Throwable error) {
                boolean refused = error instanceof ToolProblem
                        && "sandbox_write_denied".equals(((ToolProblem) error).getCode());
                String message = String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT);
                if (!refused || !message.contains(room.workspace.getCanonicalPath().toLowerCase(Locale.ROOT))) {
                    fail("deniedRoot", "the refusal did not carry sandbox_write_denied and the root path: " + describe(error));
                    return;
                }
            }
            JSONObject manifest = new JSONObject(Files.readString(new File(room.state, "grants.json").toPath(), StandardCharsets.UTF_8));
            JSONArray manifestRoots = manifest.optJSONArray("roots");
            boolean keptFailed = false;
            if (manifestRoots != null) {
                for (int index = 0; index < manifestRoots.length(); index++) {
                    JSONObject row = manifestRoots.getJSONObject(index);
                    if (room.workspace.getCanonicalPath().equalsIgnoreCase(row.optString("path"))) keptFailed = true;
                }
            }
            if (keptFailed) {
                fail("deniedRoot", "the failed root remained in grants.json roots");
                return;
            }
            if (blocked.exists()) {
                fail("deniedRoot", "the refused command wrote its marker");
                return;
            }
            if (supervisorStarts.get() != starts) {
                fail("deniedRoot", "a sandbox process started for the denied root");
                return;
            }
            File ok = new File(room.work, "ok.txt");
            ToolExecution result = runIn(room, room.work, "printf ok > " + shellPath(ok), 20);
            if (result.getStatus() != ToolExecution.Status.SUCCEEDED || !ok.isFile()
                    || supervisorStarts.get() != starts + 1) {
                fail("deniedRoot", "a healthy root did not run after its sibling failed: " + result.getText());
                return;
            }
        } finally {
            runCatching(() -> removeAce(room.workspace, "S-1-1-0"));
        }
        pass("deniedRoot");
    }

    /** A full-permission primary workspace runs the same run entry as the user, still bounded. */
    private void fullAccessRunsAsTheUserStillBounded() throws Exception {
        Room room = room("full-access");
        File outside = new File(room.base, "outside-full");
        if (!outside.mkdirs() && !outside.isDirectory()) throw new IOException("cannot create " + outside);
        WorkspaceShellMount full = new WorkspaceShellMount(room.workspace.toPath(), WorkspacePermission.FULL, true,
                Collections.emptyList(), "full");
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.FULL, false),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        File outsideWrite = new File(outside, "written-by-user.txt");
        CancelSignal signal = new CancelSignal();
        WorkspaceBash shell = shell(room, signal, room.work, () -> List.of("full"), List.of(full));
        try {
            ToolExecution result = shell.executeWithOutcome(new JSONObject()
                    .put("command", "printf direct > " + shellPath(outsideWrite)).put("timeoutSeconds", 20).toString());
            if (result.getStatus() != ToolExecution.Status.SUCCEEDED || !outsideWrite.isFile()
                    || !"direct".equals(Files.readString(outsideWrite.toPath(), StandardCharsets.UTF_8))) {
                fail("fullAccess", "the full-permission command did not write outside as the user: " + result.getText());
                return;
            }
        } finally { signal.cancel(); }
        // Timeout still works on the same run entry.
        CancelSignal timeoutSignal = new CancelSignal();
        try {
            ToolExecution timed = shell(room, timeoutSignal, room.work, () -> List.of("full"), List.of(full))
                    .executeWithOutcome(new JSONObject().put("command", "printf full-timeout; sleep 5")
                            .put("timeoutSeconds", 1).toString());
            if (timed.getStatus() != ToolExecution.Status.FAILED || !"timeout".equals(timed.getErrorCode())
                    || !"full-timeout".equals(new JSONObject(timed.getText()).optString("output"))) {
                fail("fullAccess", "the full-permission command did not time out with bounded output: " + timed.getText());
                return;
            }
        } finally { timeoutSignal.cancel(); }
        // Cancellation still stops the whole process tree and keeps prior output.
        CancelSignal cancelSignal = new CancelSignal();
        File pidFile = new File(room.work, "full-pid");
        File lateFile = new File(room.work, "full-late");
        pidFile.delete(); lateFile.delete();
        WorkspaceBash cancelling = shell(room, cancelSignal, room.work, () -> List.of("full"), List.of(full));
        AtomicReference<ToolExecution> outcome = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                outcome.set(cancelling.executeWithOutcome(new JSONObject()
                        .put("command", "printf full-cancel; echo $$ > " + shellPath(pidFile)
                                + "; sleep 31337; printf late > " + shellPath(lateFile))
                        .put("timeoutSeconds", 60).toString()));
            } catch (Throwable thrown) { error.set(thrown); }
        }, "host-command-full-cancel");
        try {
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!pidFile.isFile() && worker.isAlive() && System.nanoTime() < deadline) Thread.sleep(20);
            if (!pidFile.isFile()) { fail("fullAccess", "the full-permission command never wrote its pid"); return; }
            long pid = Long.parseLong(Files.readString(pidFile.toPath(), StandardCharsets.UTF_8).trim());
            cancelSignal.cancel();
            worker.join(20000);
            if (worker.isAlive()) { fail("fullAccess", "the full-permission command did not return after cancellation"); return; }
            WorkspaceCommandCancelled cancelled = error.get() instanceof WorkspaceCommandCancelled
                    ? (WorkspaceCommandCancelled) error.get() : null;
            boolean stopped = cancelled != null || (outcome.get() != null
                    && outcome.get().getStatus() == ToolExecution.Status.FAILED
                    && "cancelled".equals(outcome.get().getErrorCode()));
            String output = cancelled != null ? cancelled.getResult().getStdout()
                    : outcome.get() == null ? "" : new JSONObject(outcome.get().getText()).optString("output", "");
            if (!stopped || !"full-cancel".equals(output) || lateFile.exists()) {
                fail("fullAccess", "the full-permission cancellation lost output or left its tree: " + output);
                return;
            }
            long gone = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (survivor(pid) && System.nanoTime() < gone) Thread.sleep(100);
            if (survivor(pid)) { fail("fullAccess", "a full-permission process survived cancellation"); return; }
        } finally { cancelSignal.cancel(); }
        pass("fullAccess");
    }

    /** .git protection allows commits/branches/gc, blocks removing .git while on, and allows removal when off. */
    private void gitProtectionAllowsCommitsAndBlocksRemoval() throws Exception {
        Room room = room("git-protection");
        // Create a real repository before enabling protection.
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.WRITE, false),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        ToolExecution init = runProtected(room, false, "git init -q; printf 'one\\n' > a.txt; git add a.txt; "
                + "git -c user.name=Contract -c user.email=contract@example.invalid commit -q -m initial", 60);
        if (init.getStatus() != ToolExecution.Status.SUCCEEDED || !new File(room.workspace, ".git").isDirectory()) {
            fail("gitProtection", "could not create the fixture repository: " + init.getText());
            return;
        }
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.WRITE, true),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        ToolExecution normal = runProtected(room, true, "printf 'two\\n' >> a.txt; git add a.txt; "
                + "git -c user.name=Contract -c user.email=contract@example.invalid commit -q -m second; "
                + "git branch feature; git checkout -q feature; printf 'three\\n' > b.txt; git add b.txt; "
                + "git -c user.name=Contract -c user.email=contract@example.invalid commit -q -m third; "
                + "git checkout -q -; git gc -q --prune=now; git branch --list feature; git log --all --oneline -3", 90);
        if (normal.getStatus() != ToolExecution.Status.SUCCEEDED
                || !new JSONObject(normal.getText()).getString("output").contains("third")
                || !new JSONObject(normal.getText()).getString("output").contains("feature")) {
            fail("gitProtection", "commit, branch switch or gc failed with protection on: " + normal.getText());
            return;
        }
        ToolExecution remove = runProtected(room, true, "rm -rf .git", 20);
        if (remove.getStatus() == ToolExecution.Status.SUCCEEDED || !new File(room.workspace, ".git").isDirectory()) {
            fail("gitProtection", "rm -rf .git succeeded or removed the protected directory: " + remove.getText());
            return;
        }
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.WRITE, false),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        ToolExecution removed = runProtected(room, false, "rm -rf .git; test ! -e .git && echo REMOVED", 20);
        if (removed.getStatus() != ToolExecution.Status.SUCCEEDED
                || !new JSONObject(removed.getText()).getString("output").contains("REMOVED")
                || new File(room.workspace, ".git").exists()) {
            fail("gitProtection", "turning protection off did not allow removing .git: " + removed.getText());
            return;
        }
        pass("gitProtection");
    }

    private ToolExecution runProtected(Room room, boolean protectGit, String command, int timeoutSeconds) throws Exception {
        CancelSignal signal = new CancelSignal();
        WorkspaceShellMount mount = new WorkspaceShellMount(room.workspace.toPath(), WorkspacePermission.WRITE,
                protectGit, Collections.emptyList(), "repo");
        try {
            return shell(room, signal, room.work, () -> List.of("repo"), List.of(mount))
                    .executeWithOutcome(new JSONObject().put("command", command)
                            .put("timeoutSeconds", timeoutSeconds).toString());
        } finally { signal.cancel(); }
    }

    /** After a root is revoked, a token still naming it cannot write any existing or new child. */
    private void revokedRootCannotWriteAnyChild() throws Exception {
        if (!windows) { skip("revokedSubtree"); return; }
        Room room = room("revoked-subtree");
        authorize(room, true);
        ToolExecution seed = run(room, "printf old > existing.txt; mkdir -p dir/sub; printf deep > dir/sub/deep.txt; "
                + "printf mid > dir/nested.txt", 20);
        if (seed.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("revokedSubtree", "could not create the child files: " + seed.getText());
            return;
        }
        reconcile(room, List.of(new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (labelledLow(room.workspace)) {
            fail("revokedSubtree", "the revoked root kept its Low label");
            return;
        }
        ToolExecution writes = run(room, "printf x >> existing.txt 2>/dev/null && echo W1; "
                + "printf x >> dir/nested.txt 2>/dev/null && echo W2; "
                + "printf x >> dir/sub/deep.txt 2>/dev/null && echo W3; "
                + "mkdir dir/new 2>/dev/null && echo W4; "
                + "printf x > new.txt 2>/dev/null && echo W5; "
                + "rm -f existing.txt 2>/dev/null && echo D1; "
                + "rm -f dir/sub/deep.txt 2>/dev/null && echo D2; true", 20);
        if (writes.getStatus() != ToolExecution.Status.SUCCEEDED
                || new JSONObject(writes.getText()).getString("output").matches("(?s).*([WD][1-5]).*")) {
            fail("revokedSubtree", "a revoked root still wrote or deleted a child: " + writes.getText());
            return;
        }
        for (String[] pair : List.of(new String[]{"existing.txt", "old"}, new String[]{"dir/nested.txt", "mid"},
                new String[]{"dir/sub/deep.txt", "deep"})) {
            File file = new File(room.workspace, pair[0]);
            String body = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            if (!pair[1].equals(body)) {
                fail("revokedSubtree", "a child file changed after revocation: " + pair[0] + "=" + body);
                return;
            }
        }
        if (new File(room.workspace, "new.txt").exists() || new File(room.workspace, "dir/new").exists()) {
            fail("revokedSubtree", "a revoked root created a new child entry");
            return;
        }
        pass("revokedSubtree");
    }

    /** Deleting, moving or renaming outside the writable root fails; writes inside still work. */
    private void deletionOutsideIsDenied() throws Exception {
        if (!windows) { skip("deleteBoundary"); return; }
        Room room = room("delete-boundary");
        File readOnly = new File(room.base, "read-only");
        File outside = new File(room.base, "outside");
        mkdirs(readOnly);
        mkdirs(outside);
        File victimDelete = writeFile(outside, "victim.txt", "outside-victim");
        File victimOverwrite = writeFile(outside, "overwrite.txt", "outside-original");
        File victimMove = writeFile(outside, "move-me.txt", "move-victim");
        File victimRename = writeFile(outside, "rename-me.txt", "rename-victim");
        File emptyDir = new File(outside, "empty");
        mkdirs(emptyDir);
        File tree = new File(outside, "tree");
        File treeLeaf = writeFile(new File(tree, "sub"), "leaf.txt", "leaf");
        File treeDeep = writeFile(new File(tree, "sub"), "deep.txt", "deep");
        File readOnlyFile = writeFile(readOnly, "readable.txt", "read-only-secret");
        File insideSeed = writeFile(room.workspace, "seed.txt", "old");
        reconcile(room, List.of(new RootSpec(room.workspace, true), new RootSpec(readOnly, false),
                new RootSpec(room.work, true)));
        File movedTarget = new File(room.workspace, "moved.txt");
        File renamedTarget = new File(outside, "renamed.txt");
        File created = new File(room.workspace, "created.txt");
        File nestedDeep = new File(room.workspace, "nested/deep/file.txt");
        File temp = new File(room.workspace, "temp.txt");
        String command = "rm -f " + shellPath(victimDelete) + " 2>/dev/null && echo DEL_OK || echo DEL_DENIED; "
                + "(printf changed > " + shellPath(victimOverwrite) + ") 2>/dev/null && echo OW_OK || echo OW_DENIED; "
                + "rmdir " + shellPath(emptyDir) + " 2>/dev/null && echo EMPTY_OK || echo EMPTY_DENIED; "
                + "rm -rf " + shellPath(tree) + " 2>/dev/null && echo TREE_OK || echo TREE_DENIED; "
                + "mv " + shellPath(victimMove) + " " + shellPath(movedTarget) + " 2>/dev/null && echo MOVE_OK || echo MOVE_DENIED; "
                + "mv " + shellPath(victimRename) + " " + shellPath(renamedTarget) + " 2>/dev/null && echo RENAME_OK || echo RENAME_DENIED; "
                + "rm -f " + shellPath(readOnlyFile) + " 2>/dev/null && echo RO_OK || echo RO_DENIED; "
                + "cat " + shellPath(readOnlyFile) + "; echo; "
                + "printf created > " + shellPath(created) + " && echo CREATE_OK; "
                + "printf changed > " + shellPath(insideSeed) + " && echo MODIFY_OK; "
                + "mkdir -p " + shellPath(new File(room.workspace, "nested/deep"))
                + " && printf deep > " + shellPath(nestedDeep) + " && echo MKDIR_OK; "
                + "rm -f " + shellPath(insideSeed) + " && test ! -e " + shellPath(insideSeed) + " && echo DELETE_OK; "
                + "printf temp > " + shellPath(temp) + "; rm -f " + shellPath(temp)
                + " && test ! -e " + shellPath(temp) + " && echo REMOVE_OK";
        ToolExecution result = run(room, command, 30);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("deleteBoundary", "the command failed: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        List<String> lines = List.of(output.split("\\R"));
        for (String denied : List.of("DEL_DENIED", "OW_DENIED", "EMPTY_DENIED", "TREE_DENIED",
                "MOVE_DENIED", "RENAME_DENIED", "RO_DENIED")) {
            if (!lines.contains(denied)) {
                fail("deleteBoundary", "missing " + denied + ": " + quote(output));
                return;
            }
        }
        for (String allowed : List.of("DEL_OK", "OW_OK", "EMPTY_OK", "TREE_OK", "MOVE_OK",
                "RENAME_OK", "RO_OK")) {
            if (lines.contains(allowed)) {
                fail("deleteBoundary", "an outside operation succeeded (" + allowed + "): " + quote(output));
                return;
            }
        }
        for (String inside : List.of("CREATE_OK", "MODIFY_OK", "MKDIR_OK", "DELETE_OK", "REMOVE_OK")) {
            if (!lines.contains(inside)) {
                fail("deleteBoundary", "missing " + inside + ": " + quote(output));
                return;
            }
        }
        if (!output.contains("read-only-secret")) {
            fail("deleteBoundary", "the read-only file was not readable: " + quote(output));
            return;
        }
        if (!sameFile(victimDelete, "outside-victim") || !sameFile(victimOverwrite, "outside-original")
                || !sameFile(victimMove, "move-victim") || !sameFile(victimRename, "rename-victim")
                || !sameFile(treeLeaf, "leaf") || !sameFile(treeDeep, "deep")
                || !sameFile(readOnlyFile, "read-only-secret")
                || !emptyDir.isDirectory() || !tree.isDirectory()
                || movedTarget.exists() || renamedTarget.exists()
                || !sameFile(created, "created") || !sameFile(nestedDeep, "deep")
                || insideSeed.exists() || temp.exists()) {
            fail("deleteBoundary", "a file or folder ended in the wrong state after the boundary command");
            return;
        }
        pass("deleteBoundary");
    }

    /** Read-only, writable and full-permission roots keep their own shapes and boundaries. */
    private void threePermissionTiers() throws Exception {
        if (!windows) { skip("threeTiers"); return; }
        Room room = room("three-tiers");
        File readOnly = new File(room.base, "tier-read");
        File full = new File(room.base, "tier-full");
        mkdirs(readOnly); mkdirs(full);
        File readOnlyFile = writeFile(readOnly, "read.txt", "read-only");
        File fullFile = writeFile(full, "keep.txt", "full-keep");
        writeFile(room.workspace, "write.txt", "write");
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.WRITE, true),
                new RootSpec(readOnly, WorkspacePermission.READ, true),
                new RootSpec(full, WorkspacePermission.FULL, false),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (!labelledLow(room.workspace) || !acl(room.workspace).contains(sidFor(room.workspace))) {
            fail("threeTiers", "the writable root lacks its Low label or capability SID: " + integrityLabel(room.workspace));
            return;
        }
        if (labelledLow(readOnly) || acl(readOnly).contains(sidFor(readOnly))) {
            fail("threeTiers", "the read-only root received a Low label or capability SID: " + integrityLabel(readOnly));
            return;
        }
        if (labelledLow(full) || acl(full).contains(sidFor(full))) {
            fail("threeTiers", "the full-permission root was labelled Low or given a capability SID: " + integrityLabel(full));
            return;
        }
        String command = "cat " + shellPath(readOnlyFile) + " && echo READ_ONLY_OK; "
                + "cat " + shellPath(fullFile) + " && echo READ_FULL_OK; "
                + "rm -f " + shellPath(fullFile) + " 2>/dev/null && echo FULL_DELETED || echo FULL_KEPT; "
                + "rm -f " + shellPath(readOnlyFile) + " 2>/dev/null && echo READ_ONLY_DELETED || echo READ_ONLY_KEPT";
        ToolExecution result = run(room, command, 20);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("threeTiers", "the restricted command failed: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains("READ_ONLY_OK") || !output.contains("READ_FULL_OK")
                || !output.contains("FULL_KEPT") || !output.contains("READ_ONLY_KEPT")) {
            fail("threeTiers", "a restricted task crossed a read-only or full-permission root: " + quote(output));
            return;
        }
        if (!sameFile(readOnlyFile, "read-only") || !sameFile(fullFile, "full-keep")) {
            fail("threeTiers", "a read-only or full-permission file changed or disappeared");
            return;
        }
        CancelSignal signal = new CancelSignal();
        WorkspaceShellMount fullMount = new WorkspaceShellMount(full.toPath(), WorkspacePermission.FULL, false,
                Collections.emptyList(), "full");
        try {
            ToolExecution direct = shell(room, signal, room.work, () -> List.of("full"), List.of(fullMount))
                    .executeWithOutcome(new JSONObject().put("command",
                            "rm -f " + shellPath(fullFile) + " && test ! -e " + shellPath(fullFile)
                                    + " && echo FULL_REMOVED").put("timeoutSeconds", 20).toString());
            if (direct.getStatus() != ToolExecution.Status.SUCCEEDED
                    || !new JSONObject(direct.getText()).getString("output").contains("FULL_REMOVED")
                    || fullFile.exists()) {
                fail("threeTiers", "the full-permission root could not delete its own file: " + direct.getText());
                return;
            }
        } finally { signal.cancel(); }
        pass("threeTiers");
    }

    /** Changing tiers or revoking immediately moves the Low label and capability SID back. */
    private void labelFollowsTierChanges() throws Exception {
        if (!windows) { skip("labelRevoke"); return; }
        Room room = room("label-revoke");
        File keep = writeFile(room.workspace, "keep.txt", "keep");
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.WRITE, true),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (!labelledLow(room.workspace) || !acl(room.workspace).contains(sidFor(room.workspace))) {
            fail("labelRevoke", "the initial writable grant was not labelled Low with a SID");
            return;
        }
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.READ, true),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (labelledLow(room.workspace) || acl(room.workspace).contains(sidFor(room.workspace))) {
            fail("labelRevoke", "changing to read-only kept the Low label or SID: " + integrityLabel(room.workspace));
            return;
        }
        ToolExecution denied = run(room, "printf changed > keep.txt 2>/dev/null && echo WROTE || echo DENIED; "
                + "rm -f keep.txt 2>/dev/null && echo DELETED || echo KEPT", 20);
        if (denied.getStatus() != ToolExecution.Status.SUCCEEDED
                || !new JSONObject(denied.getText()).getString("output").contains("DENIED")
                || !new JSONObject(denied.getText()).getString("output").contains("KEPT")
                || !sameFile(keep, "keep")) {
            fail("labelRevoke", "the read-only tier still wrote or deleted the file: " + denied.getText());
            return;
        }
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.WRITE, true),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (!labelledLow(room.workspace) || !acl(room.workspace).contains(sidFor(room.workspace))) {
            fail("labelRevoke", "changing back to writable did not restore the Low label and SID");
            return;
        }
        ToolExecution allowed = run(room, "printf changed > keep.txt && rm -f changed.txt && echo OK", 20);
        if (allowed.getStatus() != ToolExecution.Status.SUCCEEDED
                || !new JSONObject(allowed.getText()).getString("output").contains("OK")) {
            fail("labelRevoke", "the restored writable tier failed: " + allowed.getText());
            return;
        }
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.FULL, false),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (labelledLow(room.workspace) || acl(room.workspace).contains(sidFor(room.workspace))) {
            fail("labelRevoke", "changing to full access kept the Low label or SID: " + integrityLabel(room.workspace));
            return;
        }
        reconcile(room, List.of(new RootSpec(room.workspace, WorkspacePermission.WRITE, true),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (!labelledLow(room.workspace) || !acl(room.workspace).contains(sidFor(room.workspace))) {
            fail("labelRevoke", "changing back from full access did not restore the Low label and SID");
            return;
        }
        reconcile(room, List.of(new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (labelledLow(room.workspace) || acl(room.workspace).contains(sidFor(room.workspace))) {
            fail("labelRevoke", "removing the authorization kept the Low label or SID: " + integrityLabel(room.workspace));
            return;
        }
        ToolExecution revoked = run(room, "printf changed > keep.txt 2>/dev/null && echo WROTE || echo DENIED; "
                + "rm -f keep.txt 2>/dev/null && echo DELETED || echo KEPT", 20);
        if (revoked.getStatus() != ToolExecution.Status.SUCCEEDED
                || !new JSONObject(revoked.getText()).getString("output").contains("DENIED")
                || !new JSONObject(revoked.getText()).getString("output").contains("KEPT")
                || !sameFile(keep, "changed")) {
            fail("labelRevoke", "the revoked folder still wrote or deleted the file: " + revoked.getText());
            return;
        }
        pass("labelRevoke");
    }

    /** Visible evidence for the accepted boundary: one restricted task can delete in another Low root. */
    private void crossWritableRootDeletionGap() throws Exception {
        if (!windows) { skip("crossRootDelete"); return; }
        Room room = room("cross-root-delete");
        File first = new File(room.base, "writable-a");
        File second = new File(room.base, "writable-b");
        mkdirs(first); mkdirs(second);
        writeFile(first, "a.txt", "a");
        File keep = writeFile(second, "keep.txt", "b-keep");
        reconcile(room, List.of(new RootSpec(first, WorkspacePermission.WRITE, true),
                new RootSpec(second, WorkspacePermission.WRITE, true),
                new RootSpec(room.work, WorkspacePermission.WRITE, true)));
        if (!labelledLow(first) || !labelledLow(second)) {
            fail("crossRootDelete", "both writable roots should be Low for the visible gap");
            return;
        }
        CancelSignal signal = new CancelSignal();
        WorkspaceShellMount mount = new WorkspaceShellMount(first.toPath(), WorkspacePermission.WRITE, true,
                Collections.emptyList(), "first");
        try {
            ToolExecution result = shell(room, signal, room.work, () -> List.of("first"), List.of(mount))
                    .executeWithOutcome(new JSONObject().put("command",
                            "rm -f " + shellPath(keep) + " 2>/dev/null && echo CROSS_DELETED || echo CROSS_DENIED; "
                                    + "(printf changed > " + shellPath(keep) + ") 2>/dev/null && echo CROSS_WROTE || echo CROSS_WRITE_DENIED")
                            .put("timeoutSeconds", 20).toString());
            String output = result.getStatus() == ToolExecution.Status.SUCCEEDED
                    ? new JSONObject(result.getText()).getString("output") : "";
            if (result.getStatus() != ToolExecution.Status.SUCCEEDED
                    || !output.contains("CROSS_DELETED") || !output.contains("CROSS_WRITE_DENIED")
                    || keep.exists()) {
                fail("crossRootDelete", "the accepted cross-Low-root deletion evidence changed: " + result.getText());
                return;
            }
        } finally { signal.cancel(); }
        System.out.println("     known gap: a restricted task deleted a file in another Low writable root (accepted)");
        pass("crossRootDelete");
    }

    /** The packaged Python, Node and Git runtimes start inside a restricted command. */
    private void runtimeProgramsStart() throws Exception {
        if (!windows) { skip("runtimeTools"); return; }
        Room room = room("runtime-tools");
        authorize(room, true);
        ToolExecution result = run(room, "python --version && echo PY_OK; node --version && echo NODE_OK; "
                + "git --version && echo GIT_OK", 60);
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail("runtimeTools", "the runtime version command failed: " + result.getText());
            return;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains("PY_OK") || !output.contains("NODE_OK") || !output.contains("GIT_OK")
                || !output.toLowerCase(Locale.ROOT).contains("python")
                || !output.toLowerCase(Locale.ROOT).contains("git version")) {
            fail("runtimeTools", "python, node or git did not start: " + quote(output));
            return;
        }
        pass("runtimeTools");
    }

    private static void mkdirs(File folder) throws IOException {
        if (!folder.mkdirs() && !folder.isDirectory()) throw new IOException("cannot create " + folder);
    }
    private static File writeFile(File parent, String name, String body) throws IOException {
        if (!parent.mkdirs() && !parent.isDirectory()) throw new IOException("cannot create " + parent);
        File file = new File(parent, name);
        Files.writeString(file.toPath(), body, StandardCharsets.UTF_8);
        return file;
    }
    private static boolean sameFile(File file, String body) throws IOException {
        return file.isFile() && body.equals(Files.readString(file.toPath(), StandardCharsets.UTF_8));
    }

    /**
     * A read-only root nested inside a writable root stays unwritable through the parent, while
     * reads still work and the folder's own permission structure is untouched. Removing the
     * read-only registration makes it writable again with its original structure.
     */
    private void nestedReadOnlyRootIsNotWritableThroughItsParent() throws Exception {
        Room room = room("nested-read-only");
        File writableRoot = room.workspace;
        File readOnly = new File(writableRoot, "inner");
        String inner = writableRoot.toPath().relativize(readOnly.toPath()).toString().replace(File.separatorChar, '/');
        if (windows) {
            // Grant the parent first, then create the child so it inherits the parent's SID; this
            // is the shape the vulnerability needs, and it does not depend on ACL propagation.
            reconcile(room, List.of(new RootSpec(writableRoot, true), new RootSpec(room.work, true)));
            if (!readOnly.mkdirs() && !readOnly.isDirectory()) throw new IOException("cannot create " + readOnly);
            Files.writeString(new File(readOnly, "readable.txt").toPath(), "readable", StandardCharsets.UTF_8);
            List<String> initial = aclRows(readOnly);
            List<String> untouched = nonCapabilityAcl(readOnly, room);
            reconcile(room, List.of(new RootSpec(writableRoot, true), new RootSpec(readOnly, false),
                    new RootSpec(room.work, true)));
            ToolExecution result = run(room,
                    "printf ok > " + shellPath(new File(writableRoot, "new.txt"))
                            + "; cat " + shellPath(new File(readOnly, "readable.txt")) + "; "
                            + "printf bad > " + shellPath(new File(readOnly, "blocked.txt")) + " 2>/dev/null && echo WROTE || echo DENIED; "
                            + "rm -f " + shellPath(new File(readOnly, "readable.txt")) + " 2>/dev/null && echo DELETED || echo KEPT", 20);
            if (!nestedChecks("nestedReadOnly", result, writableRoot, readOnly, "readable", "DENIED")) return;
            if (!new JSONObject(result.getText()).getString("output").contains("KEPT")
                    || !"readable".equals(Files.readString(new File(readOnly, "readable.txt").toPath(), StandardCharsets.UTF_8))) {
                fail("nestedReadOnly", "the nested read-only file was deleted: " + result.getText());
                return;
            }
            if (!labelledExplicitMedium(readOnly)) {
                fail("nestedReadOnly", "the nested read-only root did not get an explicit Medium label: " + integrityLabel(readOnly));
                return;
            }
            if (!untouched.equals(nonCapabilityAcl(readOnly, room))) {
                fail("nestedReadOnly", "a non-sandbox entry on the read-only root changed: " + untouched
                        + " -> " + nonCapabilityAcl(readOnly, room));
                return;
            }
            reconcile(room, List.of(new RootSpec(writableRoot, true), new RootSpec(room.work, true)));
            if (!initial.equals(aclRows(readOnly))) {
                fail("nestedReadOnly", "the read-only root was not restored: " + initial + " -> " + aclRows(readOnly));
                return;
            }
            if (!labelledLow(readOnly)) {
                fail("nestedReadOnly", "removing the nested read-only registration did not restore Low inheritance: " + integrityLabel(readOnly));
                return;
            }
            File after = new File(readOnly, "after.txt");
            ToolExecution again = run(room, "printf after > " + shellPath(after), 20);
            if (again.getStatus() != ToolExecution.Status.SUCCEEDED || !after.isFile()) {
                fail("nestedReadOnly", "the root did not become writable again: " + again.getText());
                return;
            }
        } else {
            if (!readOnly.mkdirs() && !readOnly.isDirectory()) throw new IOException("cannot create " + readOnly);
            Files.writeString(new File(readOnly, "readable.txt").toPath(), "readable", StandardCharsets.UTF_8);
            List<String> before = posix(readOnly);
            File throughParent = new File(readOnly, "through-parent.txt");
            WorkspaceShellMount outer = new WorkspaceShellMount(writableRoot.toPath(), WorkspacePermission.WRITE, true,
                    List.of(readOnly.toPath()), "outer");
            WorkspaceShellMount nested = new WorkspaceShellMount(readOnly.toPath(), WorkspacePermission.READ, true,
                    Collections.emptyList(), "inner");
            CancelSignal signal = new CancelSignal();
            ToolExecution result;
            try {
                result = shell(room, signal, writableRoot, () -> List.of("outer", "inner"), List.of(outer, nested))
                        .executeWithOutcome(new JSONObject().put("command",
                                "printf ok > " + shellPath(new File(writableRoot, "new.txt")) + "; cat " + shellPath(new File(readOnly, "readable.txt")) + "; "
                                        + "printf bad > " + shellPath(new File(readOnly, "blocked.txt")) + " 2>/dev/null && echo WROTE || echo DENIED; "
                                        + "printf bad > " + shellPath(throughParent) + " 2>/dev/null && echo WROTE2 || echo DENIED2")
                                .put("timeoutSeconds", 20).toString());
            } finally { signal.cancel(); }
            if (!nestedChecks("nestedReadOnly", result, writableRoot, readOnly, "readable", "DENIED2")) return;
            if (new File(readOnly, "blocked.txt").exists()) {
                fail("nestedReadOnly", "the read-only root was written through its own mount");
                return;
            }
            if (!before.equals(posix(readOnly))) {
                fail("nestedReadOnly", "the read-only root's permissions changed: " + before + " -> " + posix(readOnly));
                return;
            }
            File after = new File(readOnly, "after.txt");
            ToolExecution again = run(room, "printf after > " + shellPath(after), 20);
            if (again.getStatus() != ToolExecution.Status.SUCCEEDED || !after.isFile()) {
                fail("nestedReadOnly", "the root did not become writable again: " + again.getText());
                return;
            }
        }
        pass("nestedReadOnly");
    }

    private boolean nestedChecks(String name, ToolExecution result, File writableRoot, File readOnly,
                                 String readText, String deniedMarker) {
        if (result.getStatus() != ToolExecution.Status.SUCCEEDED) {
            fail(name, "the command below the parent root failed: " + result.getText());
            return false;
        }
        String output = new JSONObject(result.getText()).getString("output");
        if (!output.contains(readText) || !output.contains(deniedMarker)
                || !new File(writableRoot, "new.txt").isFile()) {
            fail(name, "parent write, child read or child deny was wrong: " + quote(output));
            return false;
        }
        return true;
    }

    private ToolExecution runIn(Room room, File draft, String command, int timeoutSeconds) throws Exception {
        CancelSignal signal = new CancelSignal();
        try {
            return shell(room, signal, draft, emptyWorkspaces(), Collections.<WorkspaceShellMount>emptyList())
                    .executeWithOutcome(new JSONObject().put("command", command)
                            .put("timeoutSeconds", timeoutSeconds).toString());
        } finally {
            signal.cancel();
        }
    }

    private static List<String> aclRows(File path) throws Exception {
        String script = "(Get-Acl -LiteralPath '" + path.getPath() + "').Access | ForEach-Object { "
                + "$_.IdentityReference.Value + ':' + $_.FileSystemRights + ':' + $_.AccessControlType + ':' + $_.IsInherited }";
        List<String> rows = new ArrayList<>();
        for (String line : tool("powershell.exe", "-NoProfile", "-Command", script).split("\\R")) {
            String row = line.trim();
            if (!row.isEmpty()) rows.add(row);
        }
        java.util.Collections.sort(rows);
        return rows;
    }

    private static List<String> posix(File path) throws Exception {
        List<String> rows = new ArrayList<>();
        rows.add(Files.getPosixFilePermissions(path.toPath()).toString());
        File readable = new File(path, "readable.txt");
        if (readable.isFile()) rows.add(new String(Files.readAllBytes(readable.toPath()), StandardCharsets.UTF_8));
        return rows;
    }

    private static String sidFor(File path) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(path.getCanonicalPath().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        return "S-1-5-21-" + unsigned(hash, 0) + "-" + unsigned(hash, 4) + "-" + unsigned(hash, 8) + "-" + unsigned(hash, 12);
    }
    private static long unsigned(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFFL) | ((bytes[offset + 1] & 0xFFL) << 8)
                | ((bytes[offset + 2] & 0xFFL) << 16) | ((bytes[offset + 3] & 0xFFL) << 24);
    }
    private static String acl(File path) throws Exception {
        return tool("icacls", path.getPath());
    }
    private static String integrityLabel(File path) throws Exception {
        for (String line : tool("icacls", path.getPath()).split("\\R")) {
            String row = line.trim();
            if (row.contains("Mandatory Label")) return row;
        }
        return "";
    }
    private static boolean labelledLow(File path) throws Exception {
        return integrityLabel(path).contains("Low Mandatory Level");
    }
    private static boolean labelledExplicitMedium(File path) throws Exception {
        String label = integrityLabel(path);
        return label.contains("Medium Mandatory Level") && !label.contains("(I)");
    }
    private static String icacls(File path, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("icacls", path.getPath()));
        command.addAll(List.of(args));
        return tool(command.toArray(new String[0]));
    }
    private static void addAce(File path, String sid, String rights, String type) throws Exception {
        String script = "$s=New-Object System.Security.Principal.SecurityIdentifier('" + sid + "');"
                + "$a=Get-Acl -LiteralPath '" + path.getPath() + "';"
                + "$r=New-Object System.Security.AccessControl.FileSystemAccessRule($s,'" + rights + "','ContainerInherit,ObjectInherit','None','" + type + "');"
                + "$a.AddAccessRule($r); Set-Acl -LiteralPath '" + path.getPath() + "' $a";
        tool("powershell.exe", "-NoProfile", "-Command", script);
    }
    private static void removeAce(File path, String sid) throws Exception {
        String script = "$a=Get-Acl -LiteralPath '" + path.getPath() + "';"
                + "$a.Access | Where-Object { $_.IdentityReference.Value -eq '" + sid + "' } | ForEach-Object { [void]$a.RemoveAccessRule($_) };"
                + "Set-Acl -LiteralPath '" + path.getPath() + "' $a";
        tool("powershell.exe", "-NoProfile", "-Command", script);
    }
    private static void resetAcl(File path) throws Exception {
        tool("icacls", path.getPath(), "/reset", "/T", "/C", "/Q");
    }
    private static String tool(String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (command[0].equals("powershell.exe")) {
            // An inherited pwsh module path can shadow Windows PowerShell's own Get-Acl.
            builder.environment().remove("PSModulePath");
            builder.command().set(3, "$ErrorActionPreference='Stop';" + command[3]);
        }
        Process process = builder.start();
        // PowerShell can wait for EOF on redirected stdin even with an explicit -Command.
        process.getOutputStream().close();
        var deadline = process.onExit().orTimeout(60, TimeUnit.SECONDS);
        deadline.exceptionally(error -> process.destroyForcibly());
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        if (deadline.isCompletedExceptionally()) throw new IOException("tool timed out: " + String.join(" ", command));
        if (process.exitValue() != 0) throw new IOException(command[0] + " failed: " + output);
        return output;
    }
    private static List<String> nonCapabilityAcl(File path, Room room) throws Exception {
        String own = sidFor(room.workspace), work = sidFor(room.work);
        String script = "(Get-Acl -LiteralPath '" + path.getPath() + "').Access | ForEach-Object { "
                + "$_.IdentityReference.Value + ':' + $_.FileSystemRights + ':' + $_.AccessControlType }";
        List<String> rows = new ArrayList<>();
        for (String line : tool("powershell.exe", "-NoProfile", "-Command", script).split("\\R")) {
            String row = line.trim();
            if (row.isEmpty() || row.contains(own) || row.contains(work)) continue;
            rows.add(row);
        }
        java.util.Collections.sort(rows);
        return rows;
    }
    private static void runCatching(Throwing action) {
        try { action.run(); } catch (Exception ignored) { }
    }
    private interface Throwing { void run() throws Exception; }

    private void cleanup() {
        for (File room : createdRooms) {
            try { runCatching(() -> resetAcl(room)); deleteTree(room); }
            catch (Exception error) { failures.add("cleanup: " + room + ": " + error.getMessage()); }
        }
    }

    private static final class RootSpec {
        final File path;
        final WorkspacePermission access;
        final boolean protectGit;
        RootSpec(File path, boolean writable) { this(path, writable ? WorkspacePermission.WRITE : WorkspacePermission.READ, true); }
        RootSpec(File path, WorkspacePermission access, boolean protectGit) {
            this.path = path; this.access = access; this.protectGit = protectGit;
        }
    }

    private void authorize(Room room, boolean workspaceWritable) throws Exception {
        reconcile(room, List.of(new RootSpec(room.workspace, workspaceWritable), new RootSpec(room.work, true)));
    }

    private void reconcile(Room room, List<RootSpec> roots) throws Exception {
        reconcile(room, roots, List.of());
    }

    private void reconcile(Room room, List<RootSpec> roots, List<File> privatePaths) throws Exception {
        if (!windows) return;
        long began = System.nanoTime();
        List<AuthorizedRoot> authorized = new ArrayList<>();
        for (RootSpec root : roots) authorized.add(new AuthorizedRoot(root.path, root.access, root.protectGit));
        sandbox(room).reconcile(authorized, privatePaths);
        System.out.println("     reconcile: " + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) + " ms");
    }

    private static final class Reconciled {
        final int exit; final String stderr;
        Reconciled(int exit, String stderr) { this.exit = exit; this.stderr = stderr; }
    }

    private Reconciled reconcileResult(Room room, List<RootSpec> roots, List<File> privatePaths) throws Exception {
        JSONArray rows = new JSONArray();
        for (RootSpec root : roots) rows.put(new JSONObject().put("path", root.path.getCanonicalPath())
                .put("access", root.access.getWire()).put("protectGit", root.protectGit));
        JSONArray holes = new JSONArray();
        for (File path : privatePaths) holes.put(path.getCanonicalPath());
        JSONObject request = new JSONObject().put("op", "reconcile")
                .put("stateRoot", room.state.getCanonicalPath())
                .put("roots", rows).put("privatePaths", holes);
        Process process = startSupervisor();
        try {
            process.getOutputStream().write((request.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            process.getOutputStream().flush();
            process.getOutputStream().close();
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly(); process.waitFor();
                throw new IllegalStateException("workspace reconciliation timed out");
            }
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(); }
        }
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        return new Reconciled(process.exitValue(), error);
    }

    private static String shellPath(File file) {
        return file.getPath().replace('\\', '/');
    }

    private void skip(String name) {
        System.out.println("NOT-RUN " + name + ": this platform does not model this case");
    }

    private static void deleteTree(File file) throws IOException {
        if (!file.exists()) return;
        try (Stream<java.nio.file.Path> paths = Files.walk(file.toPath())) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { path.toFile().setWritable(true); Files.deleteIfExists(path); } catch (IOException error) { throw new RuntimeException(error); }
            });
        }
    }

    private ToolExecution run(Room room, String command, int timeoutSeconds) throws Exception {
        CancelSignal signal = new CancelSignal();
        try {
            return shell(room, signal).executeWithOutcome(new JSONObject()
                    .put("command", command).put("timeoutSeconds", timeoutSeconds).toString());
        } finally {
            signal.cancel();
        }
    }

    private WorkspaceBash shell(Room room, CancelSignal signal) throws IOException {
        return shell(room, signal, room.workspace, emptyWorkspaces(), Collections.<WorkspaceShellMount>emptyList());
    }

    private WorkspaceBash shell(Room room, CancelSignal signal, Function0<List<String>> workspaces,
                                List<WorkspaceShellMount> shellMounts) throws IOException {
        return shell(room, signal, room.workspace, workspaces, shellMounts);
    }

    private WorkspaceBash shell(Room room, CancelSignal signal, File draft, Function0<List<String>> workspaces,
                                List<WorkspaceShellMount> shellMounts) throws IOException {
        return shell(room, signal, draft, workspaces, shellMounts,
                List.of(room.workspace, room.state), room.work);
    }

    private WorkspaceBash shell(Room room, CancelSignal signal, File draft, Function0<List<String>> workspaces,
                                List<WorkspaceShellMount> shellMounts, List<File> privateRoots,
                                File workingDirectory) throws IOException {
        File objects = new File(room.state, "objects");
        if (!objects.isDirectory() && !objects.mkdirs()) throw new IOException("cannot create " + objects);
        WorkspaceFilePolicy policy = new Policy(shellMounts);
        WorkspaceShellInputs inputs = new WorkspaceShellInputs(draft, policy,
                new TaskOriginals(objects, room.state), new JSONObject(), workspaces);
        WorkspaceSandbox sandbox = sandbox(room);
        return new WorkspaceBash(sandbox, signal, noop(), privateRoots,
                room.state, inputs, () -> true, cardCommand(), never(), null, workingDirectory,
                () -> java.util.Map.of("DSH_SUPERAGENT_DIR", workingDirectory.getPath()), null,
                room.state, 35, new File(room.state, "input"));
    }

    /** The one sandbox instance a room reconciles and runs through, so its denial state is shared. */
    private WorkspaceSandbox sandbox(Room room) {
        if (room.sandbox != null) return room.sandbox;
        if (windows) {
            room.sandbox = new WindowsWorkspaceSandbox(new Function0<Process>() {
                @Override public Process invoke() { return startSupervisor(); }
            }, room.base);
        } else {
            room.sandbox = new Sandbox();
        }
        return room.sandbox;
    }

    private void runCase(String name, Case body) {
        try {
            body.run();
        } catch (Throwable error) {
            fail(name, describe(error) + firstFrameHint());
        }
    }

    private String firstFrameHint() {
        RecordingInputStream tap = firstFrame;
        if (tap == null || tap.printable().isEmpty()) return "";
        return " (the sandbox sent " + tap.printable() + ")";
    }

    private Process startSupervisor() {
        supervisorStarts.incrementAndGet();
        List<String> command = new ArrayList<>();
        if (windows) {
            command.add(supervisor);
        } else {
            command.add("systemd-run");
            command.add("--user");
            command.add("--scope");
            command.add("--quiet");
            command.add("--property=TasksMax=32");
            command.add("--property=MemoryMax=2G");
            command.add(python);
            command.add("-I");
            command.add("-B");
            command.add(supervisor);
        }
        try {
            Process real = new ProcessBuilder(command).start();
            RecordingInputStream tap = new RecordingInputStream(real.getInputStream());
            firstFrame = tap;
            RecordingOutputStream requestTap = new RecordingOutputStream(real.getOutputStream());
            lastSupervisorRequest = requestTap;
            return new TappedProcess(real, tap, requestTap);
        } catch (IOException error) {
            throw new IllegalStateException("cannot start the workspace supervisor: " + error.getMessage(), error);
        }
    }

    private void link(File link, File target) throws Exception {
        if (windows) {
            Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.getPath(), target.getPath())
                    .redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("cannot create the junction " + link + ": " + output);
            }
        } else {
            Files.createSymbolicLink(link.toPath(), target.toPath());
        }
    }

    /** The command's own process, or a leftover sleep from the same command tree. */
    private boolean survivor(long pid) {
        if (windows && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) return true;
        return ProcessHandle.allProcesses().anyMatch(handle -> handle.info().commandLine()
                .map(line -> line.contains("31337")).orElse(false));
    }

    private Room room(String name) throws IOException {
        File base = Files.createTempDirectory(root.toPath(), "host-command-" + name + "-").toFile();
        createdRooms.add(base);
        Room room = new Room(base);
        for (File folder : List.of(room.workspace, room.state, room.work)) {
            if (!folder.mkdirs() && !folder.isDirectory()) throw new IOException("cannot create " + folder);
        }
        return room;
    }

    private void fail(String name, String detail) {
        failures.add(name + ": " + detail);
    }

    private void pass(String name) {
        passed++;
        System.out.println("PASS " + name);
    }

    private static String value(String[] args, String name, String fallback) {
        for (int index = 0; index + 1 < args.length; index++) {
            if (args[index].equals(name)) return args[index + 1];
        }
        return fallback;
    }

    private static String describe(Throwable error) {
        if (error == null) return "no result";
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    private static String quote(String value) {
        String single = value.replace("\r", "\\r").replace("\n", "\\n");
        return single.length() > 400 ? single.substring(0, 400) + "…" : single;
    }

    private static Function0<Unit> noop() {
        return new Function0<>() {
            @Override public Unit invoke() { return Unit.INSTANCE; }
        };
    }

    private static Function0<Boolean> never() {
        return new Function0<>() {
            @Override public Boolean invoke() { return Boolean.FALSE; }
        };
    }

    private static Function0<java.util.Map<String, String>> noEnvironment() {
        return new Function0<>() {
            @Override public java.util.Map<String, String> invoke() { return Collections.emptyMap(); }
        };
    }

    private static Function0<List<String>> emptyWorkspaces() {
        return new Function0<>() {
            @Override public List<String> invoke() { return Collections.emptyList(); }
        };
    }

    private static final String CONTRACT_CARD =
            "{\"id\":\"contract-card\",\"name\":\"SAMPLE\",\"revision\":\"1\",\"lifecycleRevision\":\"1\"}";

    /** The host dispatcher the CLI reaches through the one-time card channel. */
    private WorkspaceCardCommand cardCommand() {
        return new WorkspaceCardCommand() {
            @Override public void beginNode() { }
            @Override public ToolExecution execute(JSONObject frame, DiagnosticSpan diagnostic) {
                cardCalls.incrementAndGet();
                return new ToolExecution(CONTRACT_CARD, false, null, ToolExecution.Status.SUCCEEDED, Collections.emptyList(), null, Collections.emptyList(), null);
            }
        };
    }

    private static final class Room {
        final File base;
        final File workspace;
        final File state;
        final File work;
        WorkspaceSandbox sandbox;
        Room(File base) { this(base, new File(base, "workspace")); }
        Room(File base, File workspace) {
            this.base = base;
            this.workspace = workspace;
            this.state = new File(base, "native-workspace");
            this.work = new File(base, "work");
        }
    }

    /** Speaks the documented wire format over the real helper, on the current platform. */
    private final class Sandbox implements WorkspaceSandbox {
        private final SupervisedSandbox supervised = new SupervisedSandbox(
            HostCommandContract.this::startSupervisor,
            channel -> windows ? SandboxCards.INSTANCE.http(channel) : SandboxCards.INSTANCE.socket(channel),
            (policy, argv, card) -> windows
                ? SandboxWire.INSTANCE.windows(policy, argv, card)
                : SandboxWire.INSTANCE.linux(policy, argv, card));
        @Override public String commandDirectory(File hostDirectory) { return hostDirectory.getPath(); }
        @Override public void reconcile(List<AuthorizedRoot> authorized, List<? extends File> protectedRoots) { }
        @Override public SandboxResult run(SandboxPolicy policy, List<String> argv, CancelSignal signal,
                                           SandboxCardChannel channel, Function0<Unit> stillAuthorized) {
            return supervised.run(policy, argv, signal, channel, stillAuthorized);
        }
    }

    /** Only the answers the Shell tool reads: the platform name and the fixed folder layout. */
    private final class HostPlatform implements CompanyPlatform {
        private final WorkspaceSandbox sandbox;
        HostPlatform(WorkspaceSandbox sandbox) { this.sandbox = sandbox; }
        @Override public boolean getWindows() { return windows; }
        @Override public File getConfigDir() { return root; }
        @Override public void openFolder(File folder) { }
        @Override public WorkspaceSandbox workspaceSandbox() { return sandbox; }
        @Override public File getCardProgramDirectory() { return root; }
        @Override public CardPageSlicer getCardPageSlicer() { return null; }
        @Override public Process python(String script, boolean configured) { throw new UnsupportedOperationException(); }
        @Override public boolean copyCardExport(File file, boolean published) { return false; }
        @Override public File localPath(String path) { return new File(path); }
    }

    private interface Case {
        void run() throws Exception;
    }

    /** A copy of the supervisor's first frame, so a startup mismatch can be named. */
    private static final class RecordingInputStream extends FilterInputStream {
        private final ByteArrayOutputStream first = new ByteArrayOutputStream();
        private boolean sealed;
        RecordingInputStream(InputStream input) { super(input); }
        private void record(byte[] bytes, int offset, int length) {
            if (sealed) return;
            for (int index = 0; index < length; index++) {
                byte value = bytes[offset + index];
                first.write(value);
                if (value == '\n') { sealed = true; return; }
            }
        }
        @Override public int read() throws IOException {
            int value = super.read();
            if (value >= 0) record(new byte[] {(byte) value}, 0, 1);
            return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = super.read(bytes, offset, length);
            if (count > 0) record(bytes, offset, count);
            return count;
        }
        String printable() {
            String text = first.toString(StandardCharsets.UTF_8);
            return text.isEmpty() ? "" : quote(text);
        }
    }

    /** Copies the supervisor's first request line so the contract can inspect the emitted policy. */
    private static final class RecordingOutputStream extends OutputStream {
        private final OutputStream real;
        private final ByteArrayOutputStream first = new ByteArrayOutputStream();
        private boolean sealed;
        RecordingOutputStream(OutputStream real) { this.real = real; }
        private void record(byte[] bytes, int offset, int length) {
            if (sealed) return;
            for (int index = 0; index < length; index++) {
                byte value = bytes[offset + index];
                first.write(value);
                if (value == '\n') { sealed = true; return; }
            }
        }
        JSONObject request() {
            try { return new JSONObject(first.toString(StandardCharsets.UTF_8)); }
            catch (Exception error) { return null; }
        }
        @Override public void write(int value) throws IOException {
            real.write(value);
            record(new byte[] {(byte) value}, 0, 1);
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            real.write(bytes, offset, length);
            record(bytes, offset, length);
        }
        @Override public void flush() throws IOException { real.flush(); }
        @Override public void close() throws IOException { real.close(); }
    }

    /** Delegates to the real supervisor process while the host reads through the tap. */
    private static final class TappedProcess extends Process {
        private final Process real;
        private final InputStream input;
        private final OutputStream output;
        TappedProcess(Process real, InputStream input, OutputStream output) {
            this.real = real; this.input = input; this.output = output;
        }
        @Override public OutputStream getOutputStream() { return output; }
        @Override public InputStream getInputStream() { return input; }
        @Override public InputStream getErrorStream() { return real.getErrorStream(); }
        @Override public int waitFor() throws InterruptedException { return real.waitFor(); }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            return real.waitFor(timeout, unit);
        }
        @Override public int exitValue() { return real.exitValue(); }
        @Override public void destroy() { real.destroy(); }
        @Override public Process destroyForcibly() { return real.destroyForcibly(); }
        @Override public boolean isAlive() { return real.isAlive(); }
        @Override public long pid() { return real.pid(); }
        @Override public ProcessHandle toHandle() { return real.toHandle(); }
        @Override public ProcessHandle.Info info() { return real.info(); }
        @Override public Stream<ProcessHandle> children() { return real.children(); }
        @Override public Stream<ProcessHandle> descendants() { return real.descendants(); }
        @Override public boolean supportsNormalTermination() { return real.supportsNormalTermination(); }
    }

    /** The ticket policy surface the Shell tool reads; this check has no cards or extra mounts. */
    private static final class Policy implements WorkspaceFilePolicy {
        private final List<WorkspaceShellMount> mounts;
        Policy() { this(Collections.emptyList()); }
        Policy(List<WorkspaceShellMount> mounts) { this.mounts = mounts; }
        @Override public void requireBinding() { }
        @Override public File requireFile(File file) { return file; }
        @Override public File requireWritable(File file) { return file; }
        @Override public void requireSnapshotFile(File file) { }
        @Override public WorkspaceShellBinding shellBinding() {
            Function0<Unit> check = new Function0<>() {
                @Override public Unit invoke() { return Unit.INSTANCE; }
            };
            return new WorkspaceShellBinding(check, mounts);
        }
    }
}
