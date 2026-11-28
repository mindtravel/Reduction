import {readFileSync} from 'node:fs';

export const modelResolutionCases = JSON.parse(readFileSync(
  new URL('./fixtures/model-resolution.json', import.meta.url), 'utf8'));

// A synchronous local-facts bridge. It matches native-verified inputs exactly;
// it contains no credential, profile-readiness, or routing policy.
export function installModelResolutionFixture(cases, paired = null) {
  const canonical = value => JSON.stringify(value, function(key, item) {
    return item && !Array.isArray(item) && typeof item === 'object'
      ? Object.fromEntries(Object.keys(item).sort().map(name => [name, item[name]])) : item;
  });
  const fixture = window.modelResolutionFixture = {paired, calls:[]};
  window.Android.resolveModelProfile = (role, raw) => {
    const draft = JSON.parse(raw);
    const input = {role, plugin:draft.plugin, api:draft[draft.plugin] ?? null, paired:fixture.paired ?? null};
    fixture.calls.push(input);
    const matches = cases.filter(row => canonical(input) === canonical({
      role:row.role, plugin:row.plugin, api:row.api, paired:row.paired
    }));
    if (matches.length !== 1 || !matches[0].response)
      throw new Error('Missing or ambiguous native model fixture: ' + role + '/' + draft.plugin);
    return JSON.stringify(matches[0].response);
  };
}
