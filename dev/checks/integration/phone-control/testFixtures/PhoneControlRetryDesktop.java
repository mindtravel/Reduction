package com.mindtravel.reduction.checks.phonecontrol;

import com.mindtravel.reduction.runtime.config.AppSettings;
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding;
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint;
import com.mindtravel.reduction.runtime.model.ChatGateway;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Test-only Java boundary permits exercising the desktop's internal Kotlin endpoint. */
public final class PhoneControlRetryDesktop {
    private final PhoneAssistantEndpoint endpoint;

    public PhoneControlRetryDesktop(
            File config, AppSettings settings, Supplier<String> identity, ChatGateway upstream) {
        endpoint = new PhoneAssistantEndpoint(
                config, () -> settings, ignored -> "", identity::get,
                () -> { throw new AssertionError("No workspace catalog in model transport fixture"); },
                source -> new JSONArray(), (source, id, receipt) -> false,
                upstream, null, () -> null,
                () -> new AssistantToolBinding(Collections.emptyList(), Collections.emptyList()),
                (action, args) -> { throw new AssertionError("Unexpected task operation"); },
                null, () -> "", () -> false,
                ignored -> com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess.Companion.resolve(ignored, scope -> ""),
                (cfg, access, turn) -> { throw new AssertionError("No workspace binding in model transport fixture"); });
    }

    public void grant(String identity) {
        endpoint.authorizeLibraryPeer(identity);
    }

    public JSONObject exchange(String identity, JSONObject payload) {
        return endpoint.handle(identity, payload,
                payload.toString().getBytes(StandardCharsets.UTF_8).length);
    }

    public static BufferedReader input() {
        return new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    }

    public static long pid(Process process) throws ReflectiveOperationException {
        return ((Number) Process.class.getMethod("pid").invoke(process)).longValue();
    }

    public static long currentPid() throws ReflectiveOperationException {
        Class<?> type = Class.forName("java.lang.ProcessHandle");
        Object current = type.getMethod("current").invoke(null);
        return ((Number) type.getMethod("pid").invoke(current)).longValue();
    }
}
