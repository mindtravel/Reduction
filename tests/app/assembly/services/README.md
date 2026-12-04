# Service binding contract tests

This test-first suite freezes service credential isolation and configuration/attempt invalidation. No production behavior is implemented here. The normative documents are [service capabilities](../../../../docs/plugin/model/service-capabilities.md), [tool access](../../../../docs/plugin/harness/tool-access.md), and [Realtime](../../../../docs/plugin/standard/voice/gpt-realtime.md).

## Small SPI

ServiceBindingContractDriver provides snapshot(), configure(change), bind(callerContext), audit(), and close(). A bound session exposes invoke(request). Factory.open(root, fixtures) creates the real SUT within an isolated temporary root.

CallerContext.ToolAccess contains host identity and an actual SUT configuration snapshot. HostIdentity keeps actor, executionProfile and resourceScope separate, with library/workspace, stage, attempt, generation, grant and catalog revisions. Align these fixture fields with the role suite's context fixture; do not share or duplicate a production permission table.

CallerContext.UserIntent is a distinct host-created lease for direct user ASR recording or TTS preview. It has no fabricated Chief/Staff role and cannot authorize a model search. The production adapter maps HostAuthority data to real host-authority inputs; it must not turn a missing workspace/actor into unrestricted permission.

Wire service IDs are search/asr/tts/realtime. MODEL_ORCHESTRATOR is the test slot model.orchestrator and must map to the existing roleModels.orchestrator binding. It must not create a shared model credential or replace assistant/orchestrator/worker. Snapshots retain all three actual model-role revisions.

MODEL_ORCHESTRATOR in fixture provider metadata means model capability used by the Orchestrator role, not a new production service ID. Audit projections distinguish TOOL_ACCESS from USER_INTENT; direct user events have an intent lease and no Orchestrator/Worker actor.

Configuration changes are explicit credential writes, atomic binding saves with expected revision, disables, legacy voice-key import and library switches. PutCredential carries the exact service kind, provider and allowed endpoint as well as reference/value. ProductionDriver must map that supplied scope to real endpoint/credential records, including their actual revisions; it cannot guess scope from a later binding or stage credentials in an adapter-owned authorization map.

Both endpoint alternatives in the endpoint ABA and stale-save fixtures are provisioned with compatible scoped credentials before the negative operation. Switching A to B never requires sending an A-only credential to B. The ABA negative keeps the original authoritative attempt/generation unchanged. Only after it is rejected does the fixture close the old session, await confirmed release, explicitly advance the host attempt/generation, and bind the fresh positive. Direct-user operations instead close the old session and obtain a new user-intent lease.

## ProductionDriver requirements

Register exactly one test-only implementation of ServiceBindingContractDriver.Factory using ServiceLoader:

~~~text
app/assembly/test/resources/META-INF/services/com.mindtravel.reduction.app.assembly.services.ServiceBindingContractDriver$Factory
~~~

Put the implementation class's binary name in that file. No implementation or registration is supplied before the real SUT exists. Missing factory is an assertion failure prefixed UNIMPLEMENTED_DRIVER, not a skip. Multiple factories or mapping/dependency problems are HARNESS_ERROR; a compile error is a build blocker, not a failed behavior assertion.

Map only real entry points:

- Reuse the search-first SearchSettings, CapabilityContext, CapabilityAccess and CapabilityResolver production path, and extend that same path to the other services. Do not create another parallel production service/permission framework. Preserve the search-capability protocol tests owned by the other workstream.
- AppSettings / LibrarySettings / SettingsEdit and the real credential store own persistence, readiness, revision and migration.
- The production service registry/ModelGraph/real SearchGateway integration chooses the provider and credential. Existing services can be wrapped through real ports; no real HTTP or model calls are needed.
- The production composite ToolRegistry and ToolAccessContext perform authorization and stale-context checks.
- RealtimeTool injects a complete successful provider function-call response into the actual Realtime/unified tool entry. It must not directly call the probe or bypass full-response/epoch validation.
- Actual diagnostic/business receipt storage supplies audit(). Do not synthesize expected events in the adapter.

ProviderDefinition, HostAuthority, the clock and backend replies are controlled fixture DATA. Pass host facts into the production host-authority source; never trust role/workspace fields from request JSON. bind must not update that independent authority to match a presented caller context. ProductionDriver must not decide authorization, provider selection, credential fallback, revision validity, outcome classification, redaction, or retry behavior.

ProviderBackend only records what the real gateway/adapter receives and returns controlled data. credentialUsed is a synthetic test canary captured at that boundary, not a value reconstructed from expected configuration. ToolProbe is a harmless registered tool body with a counter and no policy. Adapters may translate these fixtures into existing ChatGateway/SearchGateway/AudioGateway ports without implementing routing.

ProviderDefinition declares REQUIRED or NONE as capability metadata. NONE uses credentialRef=null and no transmitted credential; a missing required credential remains an error. CredentialReadProbe passively observes real secret reads/reveals at the protected-store/Resolver boundary, not harmless non-secret metadata inspection. It must not be manufactured from expected configuration or backend headers. The NONE case first performs a REQUIRED-provider positive and requires a real probe observation, then proves no further key access while saving/binding/invoking the NONE provider.

## Assertions

The frozen 18 tests cover independent model.orchestrator/search/asr/tts/realtime bindings; voice-key-only missing search; model switching without rewriting assistant/worker; atomic endpoint/key/revision saves; credential and endpoint ABA; library changes; missing REQUIRED credentials and unsupported capabilities; empty-result success; query/provider/time/digest/authority auditing; auth failure and secret redaction; return-time revocation; independent Realtime keys and old-epoch tools; direct-user intent leases without model-role impersonation; and an explicit NONE provider that succeeds without reading any key.

Every denial test includes either a configured positive or checks a later fresh positive. Missing capability or credentials may be rejected during configuration or invocation; neither may produce a provider call. Other service keys cannot be fallback credentials.

The controlled clock advances at the backend boundary. Receipt digestMaterial must come from actual persisted production evidence and contain the received search URL/summary; contentDigest must be its SHA-256. Provider raw replies may contain canaries, but public results and audit records must not.

## Run and status

After coordinating the single Gradle writer:

~~~sh
bash gradlew :app:assembly:test --tests 'com.mindtravel.reduction.app.assembly.services.ServiceBindingContractTest'
~~~

This is a focused module test, not a full release build. The root build can still run declared prerequisites. If another agent owns Gradle output, wait or use an explicitly isolated compilation directory for syntax/ABI checks.

The initial expected status is UNIMPLEMENTED_DRIVER RED. A standalone compile/JUnit run proves only that the test contract compiles and honestly requires a driver. It does not prove production behavior, Windows wiring, real provider support, or a live Realtime session. Baseline commands, source hashes and blockers are kept in the external tool-access-refactor evidence directory.

Do not make the suite green with a test-only router/authorization implementation, weakened assertions, @Ignore, assumed roles, test-name branches, or copied fake audit rows.

