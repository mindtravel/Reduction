package com.mindtravel.reduction.checks.phonecontrol;

import com.mindtravel.reduction.runtime.config.AppSettings;
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding;
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;

/** Only exposes the internal desktop endpoint to the Android JVM integration test. */
public final class PhoneTaskControlDesktop {
    public interface Authority { <T> T withCurrent(Supplier<T> action); }
    public interface Control { Object execute(String action, JSONObject args, Authority authority); }
    private final PhoneAssistantEndpoint endpoint;
    public PhoneTaskControlDesktop(File folder, Supplier<AppSettings> settings, Function<String,String> scope,
            Supplier<String> identity, Supplier<String> library, BiFunction<String,JSONObject,Object> view, Control control) {
        endpoint = new PhoneAssistantEndpoint(folder,settings::get,scope::apply,identity::get,library::get,
            source -> new JSONArray(),(source,id,receipt) -> false,null,null,() -> null,
            () -> new AssistantToolBinding(Collections.emptyList(),Collections.emptyList()),view::apply,
            control == null ? null : (action,args,authorization) -> control.execute(action,args,new Authority() {
                @Override public <T> T withCurrent(Supplier<T> block) { return authorization.withCurrent(block::get); }
            }),
            () -> "",() -> false,
            ignored -> com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess.Companion.resolve(ignored,scope::apply),
            (cfg,access,turn) -> { throw new AssertionError("Task management does not construct Assistant workspace tools"); });
    }
    public void grant(String identity) { endpoint.authorizeLibraryPeer(identity); }
    public void revoke() { endpoint.manage("revoke",null); }
    public JSONObject exchange(String identity, JSONObject payload) {
        return endpoint.handle(identity,payload,payload.toString().getBytes(StandardCharsets.UTF_8).length);
    }
}
