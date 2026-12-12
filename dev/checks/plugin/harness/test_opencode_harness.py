import importlib.util
import json
import os
import signal
import subprocess
from pathlib import Path
import tempfile
import time
import unittest
import uuid
from unittest.mock import patch


ROOT = next(parent for parent in Path(__file__).resolve().parents if (parent / 'settings.gradle.kts').is_file())
DRIVER = ROOT / 'plugin/harness/opencode/resources/harness/opencode.py'
spec = importlib.util.spec_from_file_location('opencode_harness', DRIVER)
driver = importlib.util.module_from_spec(spec)
spec.loader.exec_module(driver)


class OpenCodeHarnessTest(unittest.TestCase):
    traces = []

    @classmethod
    def tearDownClass(cls):
        print(json.dumps({'opencodeTraces': cls.traces}))

    def observe(self, *steps):
        self.traces.append([{'event': event, 'state': state} for event, state in steps])

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='reduction-opencode-')
        self.root = Path(self.temporary.name)
        self.project = self.root / 'project'
        self.project.mkdir()
        self.environment = patch.dict(os.environ, {key: str(self.root / name) for key, name in (
            ('XDG_CONFIG_HOME', 'config'), ('XDG_DATA_HOME', 'data'),
            ('XDG_STATE_HOME', 'state'), ('XDG_CACHE_HOME', 'cache'))})
        self.environment.start()
        self.executable = self.root / 'opencode'
        self.executable.write_text('''#!/usr/bin/python3
import json, os, sys, time, subprocess
from pathlib import Path
prompt = sys.stdin.read()
print(json.dumps({'type':'text','sessionID':'ses_fixture','part':{'text':json.dumps({
    'prompt': prompt, 'arguments': sys.argv[1:], 'permission': json.loads(os.environ['OPENCODE_CONFIG_CONTENT'])['permission']
})}}), flush=True)
if prompt == 'escape-child':
    subprocess.Popen([sys.executable, '-c', "import time; from pathlib import Path; time.sleep(2); Path('escaped-late').write_text('BAD')"], start_new_session=True)
    print(json.dumps({'type':'text','part':{'text':'CHILD_STARTED'}}), flush=True)
    time.sleep(120)
elif prompt == 'check-mounts':
    outcomes = {}
    for name in ('source.txt', 'outside-link', 'private.txt', 'nested/secret'):
        try:
            outcomes[name] = Path(name).read_text()
        except OSError:
            outcomes[name] = 'DENIED'
    try:
        Path('created.txt').write_text('FROM_OPEN_CODE')
        outcomes['write'] = True
    except OSError:
        outcomes['write'] = False
    print(json.dumps({'type':'text','part':{'text':json.dumps(outcomes)}}), flush=True)
elif prompt == 'wait':
    time.sleep(120)
elif prompt == 'error':
    print(json.dumps({'type':'error','error':{'message':'fixture model failed'}}), flush=True)
else:
    print(json.dumps({'type':'text','part':{'text':'verified end'}}), flush=True)
''', encoding='utf-8')
        self.executable.chmod(0o700)

    def tearDown(self):
        try:
            driver.dispatch({'action':'stop_all', 'root':str(self.root / 'harness')})
        finally:
            self.environment.stop()
            self.temporary.cleanup()

    def request(self, prompt='hello', write=False, session=''):
        return {'action':'start', 'request':str(uuid.uuid4()), 'root':str(self.root / 'harness'),
                'directory':str(self.project), 'write':write, 'session':session, 'prompt':prompt,
                'timeout':10, 'excluded':[], 'executable':str(self.executable), 'driver':DRIVER.read_text()}

    def status(self, run):
        return driver.dispatch({'action':'status', 'run':run, 'root':str(self.root / 'harness')})

    def wait_for(self, run, terminal=True):
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            result = self.status(run)
            if terminal and result['status'] not in ('starting', 'running'):
                return result
            if not terminal and result['output']:
                return result
            time.sleep(0.05)
        self.fail('OpenCode fixture did not reach the expected observable state')

    def test_independent_session_result_survives_controller_reload(self):
        request = self.request(session='ses_previous')
        accepted = driver.dispatch(request)
        result = self.wait_for(accepted['run'])
        self.assertEqual(result['status'], 'done')
        self.assertEqual(result['session'], 'ses_fixture')
        self.assertIn('verified end', result['output'])
        packet = json.loads(result['output'].splitlines()[0])
        self.assertEqual(packet['arguments'], ['run', '--pure', '--format', 'json', '--dir',str(self.project),'--agent','plan','--session','ses_previous'])
        self.assertEqual(packet['permission']['edit']['*'], 'deny')
        self.assertEqual(packet['permission']['bash'], 'deny')
        self.assertEqual(driver.dispatch(request)['run'], accepted['run'])
        self.assertEqual(len(list((self.root / 'harness/runs').iterdir())), 1)
        self.assertEqual(self.status(accepted['run'])['output'], result['output'])
        self.assertFalse((self.root / 'workspace-chiefs').exists())
        self.observe(('OC05', 'Running'), ('OC07', 'Running'), ('OC08', 'Done'))

    def test_managed_workspace_is_created_reused_and_cannot_read_parent_data(self):
        workspace = self.root / 'harness/workspace'
        first = dict(self.request(write=True), directory=str(workspace), managedWorkspace=True)
        accepted = driver.dispatch(first)
        result = self.wait_for(accepted['run'])
        self.assertEqual(result['status'], 'done')
        self.assertTrue(result['managedWorkspace'])
        self.assertTrue(workspace.is_dir())
        (workspace / 'source.txt').write_text('PRESERVED_WORK')
        secret = self.root / 'harness/settings-secret'
        secret.write_text('APP_PRIVATE')
        (workspace / 'outside-link').symlink_to(secret)
        (workspace / 'private.txt').symlink_to(secret)
        request = dict(self.request('check-mounts', write=True), directory=str(workspace), managedWorkspace=True)
        second = driver.dispatch(request)
        result = self.wait_for(second['run'])
        self.assertEqual(result['status'], 'done')
        observed = json.loads(result['output'].splitlines()[-1])
        self.assertEqual(observed['source.txt'], 'PRESERVED_WORK')
        self.assertEqual(observed['outside-link'], 'DENIED')
        self.assertEqual(observed['private.txt'], 'DENIED')
        self.assertTrue(observed['write'])
        self.assertEqual((workspace / 'created.txt').read_text(), 'FROM_OPEN_CODE')
        self.assertEqual(secret.read_text(), 'APP_PRIVATE')
        self.assertEqual(self.status(second['run'])['directory'], str(workspace))

    def test_managed_workspace_rejects_links_and_forged_stored_paths(self):
        workspace = self.root / 'harness/workspace'
        request = dict(self.request(), directory=str(workspace), managedWorkspace=True)
        accepted = driver.dispatch(request)
        self.assertEqual(self.wait_for(accepted['run'])['status'], 'done')
        folder = self.root / 'harness/runs' / accepted['run']
        state_path = folder / 'state.json'
        original = json.loads(state_path.read_text())
        driver.save(state_path, dict(original, directory=str(self.project)))
        with self.assertRaisesRegex(ValueError, '内部工作目录'):
            self.status(accepted['run'])
        driver.save(state_path, original)
        workspace.rmdir()
        workspace.symlink_to(self.project, target_is_directory=True)
        try:
            with self.assertRaisesRegex(ValueError, '内部工作目录'):
                self.status(accepted['run'])
            with self.assertRaisesRegex(ValueError, '内部工作目录'):
                driver.dispatch(dict(request, request=str(uuid.uuid4())))
            self.assertEqual(list(self.project.iterdir()), [])
        finally:
            workspace.unlink()
            workspace.mkdir()
        with self.assertRaisesRegex(ValueError, '内部工作目录'):
            driver.dispatch(dict(request, request=str(uuid.uuid4()), directory=str(self.project)))

    def test_managed_result_hides_paths_before_pagination_and_diagnostic_tail(self):
        workspace = self.root / 'harness/workspace'
        request = dict(self.request(), directory=str(workspace), managedWorkspace=True)
        accepted = driver.dispatch(request)
        self.assertEqual(self.wait_for(accepted['run'])['status'], 'done')
        folder = self.root / 'harness/runs' / accepted['run']
        raw = 'x' * 11995 + str(workspace) + '/result.md' + 'y' * 13000
        event_file = folder / 'events.jsonl'
        event_file.write_text(json.dumps({'type':'text', 'part':{'text':raw}}))
        original_events = event_file.read_bytes()
        state_file = folder / 'state.json'
        record = json.loads(state_file.read_text())
        record.update(status='failed', error='Failure at ' + str(workspace))
        driver.save(state_file, record)
        diagnostic = str(workspace) + '/result.md' + 'z' * 3995
        (folder / 'stderr.txt').write_text(diagnostic)
        pages = []
        offset = 0
        while True:
            result = driver.dispatch({'action':'status', 'run':accepted['run'], 'root':str(self.root / 'harness'), 'offset':offset})
            pages.append(result['output'])
            if offset == 0:
                self.assertEqual(result['nextOffset'], 11995 + len(str(workspace)))
            self.assertNotIn(str(workspace), result['error'])
            self.assertEqual(result['diagnostic'], diagnostic.replace(str(workspace), '[应用内部目录]')[-4000:])
            if 'nextOffset' not in result:
                break
            offset = result['nextOffset']
        self.assertEqual(''.join(pages), raw.replace(str(workspace), '[应用内部目录]'))
        self.assertEqual(event_file.read_bytes(), original_events)

    def test_stop_confirms_process_exit_and_keeps_queryable_receipt(self):
        accepted = driver.dispatch(self.request('wait', write=True))
        running = self.wait_for(accepted['run'], terminal=False)
        packet = json.loads(running['output'])
        self.assertEqual(packet['permission']['edit']['*'], 'allow')
        self.assertEqual(packet['permission']['external_directory'], 'deny')
        stopped = driver.dispatch({'action':'stop','run':accepted['run'],'root':str(self.root / 'harness')})
        self.assertEqual(stopped['status'], 'cancelled')
        folder = self.root / 'harness/runs' / accepted['run']
        record = json.loads((folder / 'state.json').read_text())
        self.assertFalse(driver.alive(record['process']))
        self.assertEqual(self.status(accepted['run'])['status'], 'cancelled')
        self.observe(('OC05', 'Running'), ('OC09', 'Stopped'))

    def test_duplicate_request_and_busy_session_cannot_start_second_process(self):
        request = self.request('wait', session='ses_shared')
        accepted = driver.dispatch(request)
        self.wait_for(accepted['run'], terminal=False)
        with self.assertRaises(ValueError):
            driver.dispatch(dict(request, prompt='changed'))
        with self.assertRaises(ValueError):
            driver.dispatch(self.request(session='ses_shared'))
        self.assertEqual(len(list((self.root / 'harness/runs').iterdir())), 1)

    def test_native_error_event_cannot_be_reported_as_success(self):
        accepted = driver.dispatch(self.request('error'))
        result = self.wait_for(accepted['run'])
        self.assertEqual(result['status'], 'failed')
        self.assertIn('fixture model failed', result['output'])
        record = json.loads((self.root / 'harness/runs' / accepted['run'] / 'state.json').read_text())
        self.assertEqual(record['status'], 'failed')
        self.observe(('OC05', 'Running'), ('OC10', 'Failed'))

    def test_generated_session_is_persisted_and_refuses_concurrent_or_other_directory_use(self):
        accepted = driver.dispatch(self.request('wait'))
        running = self.wait_for(accepted['run'], terminal=False)
        folder = self.root / 'harness/runs' / accepted['run']
        self.assertEqual(json.loads((folder / 'session.json').read_text())['session'], 'ses_fixture')
        with self.assertRaisesRegex(ValueError, '已有运行'):
            driver.dispatch(self.request(session=running['session']))
        driver.dispatch({'action':'stop', 'run':accepted['run'], 'root':str(self.root / 'harness')})
        other = self.root / 'other-project'
        other.mkdir()
        with self.assertRaisesRegex(ValueError, '原授权目录'):
            driver.dispatch(dict(self.request(session=running['session']), directory=str(other)))
        resumed = driver.dispatch(self.request(session=running['session']))
        self.assertEqual(self.wait_for(resumed['run'])['status'], 'done')
        self.observe(('OC05', 'Running'), ('OC11', 'Running'), ('OC09', 'Stopped'))

    def test_each_run_keeps_its_own_driver_bytes(self):
        first = self.request('wait')
        accepted = driver.dispatch(first)
        self.wait_for(accepted['run'], terminal=False)
        second = dict(self.request(), driver=DRIVER.read_text() + '\n# later version\n')
        other = driver.dispatch(second)
        self.assertEqual(self.wait_for(other['run'])['status'], 'done')
        runs = self.root / 'harness/runs'
        self.assertEqual((runs / accepted['run'] / 'driver.py').read_text(), first['driver'])
        self.assertEqual((runs / other['run'] / 'driver.py').read_text(), second['driver'])
        self.assertFalse((self.root / 'harness/driver.py').exists())

    def test_real_namespace_enforces_read_write_and_excluded_paths(self):
        (self.project / 'source.txt').write_text('PROJECT_SOURCE')
        (self.root / 'outside').write_text('OUTSIDE_SECRET')
        (self.project / 'outside-link').symlink_to(self.root / 'outside')
        (self.project / 'private.txt').write_text('PRIVATE_SECRET')
        (self.project / 'nested').mkdir()
        (self.project / 'nested/secret').write_text('NESTED_SECRET')
        excluded = [str(self.project / 'nested'), str(self.project / 'private.txt')]
        for writable in (False, True):
            accepted = driver.dispatch(dict(self.request('check-mounts', write=writable), excluded=excluded))
            result = self.wait_for(accepted['run'])
            self.assertEqual(result['status'], 'done', result)
            observed = json.loads(result['output'].splitlines()[-1])
            self.assertEqual(observed['source.txt'], 'PROJECT_SOURCE')
            self.assertEqual(observed['outside-link'], 'DENIED')
            self.assertIn(observed['private.txt'], ('', 'DENIED'))
            self.assertEqual(observed['nested/secret'], 'DENIED')
            self.assertEqual(observed['write'], writable)
            self.assertEqual((self.project / 'created.txt').exists(), writable)
            self.observe(('OC12', 'Running'), ('OC08', 'Done'))
        self.assertEqual((self.project / 'created.txt').read_text(), 'FROM_OPEN_CODE')
        self.assertEqual((self.root / 'outside').read_text(), 'OUTSIDE_SECRET')
        self.assertEqual((self.project / 'nested/secret').read_text(), 'NESTED_SECRET')

    def test_stop_terminates_a_child_that_started_its_own_session(self):
        accepted = driver.dispatch(self.request('escape-child', write=True))
        deadline = time.monotonic() + 5
        while 'CHILD_STARTED' not in self.status(accepted['run'])['output']:
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.05)
        stopped = driver.dispatch({'action':'stop', 'run':accepted['run'], 'root':str(self.root / 'harness')})
        self.assertEqual(stopped['status'], 'cancelled')
        time.sleep(2.1)
        self.assertFalse((self.project / 'escaped-late').exists())
        self.observe(('OC05', 'Running'), ('OC13', 'Stopped'))

    def test_lost_supervisor_interrupts_the_remaining_process_namespace(self):
        accepted = driver.dispatch(self.request('escape-child', write=True))
        deadline = time.monotonic() + 5
        while 'CHILD_STARTED' not in self.status(accepted['run'])['output']:
            self.assertLess(time.monotonic(), deadline)
            time.sleep(0.05)
        folder = self.root / 'harness/runs' / accepted['run']
        record = json.loads((folder / 'state.json').read_text())
        self.assertTrue(driver.alive(record['worker']))
        os.kill(record['worker']['pid'], signal.SIGKILL)
        driver.SUPERVISORS[accepted['run']].wait(timeout=3)
        result = self.status(accepted['run'])
        self.assertEqual(result['status'], 'interrupted')
        self.assertFalse(driver.alive(record['process']))
        time.sleep(2.1)
        self.assertFalse((self.project / 'escaped-late').exists())
        self.observe(('OC05', 'Running'), ('OC10', 'Failed'))

    def test_installed_cli_starts_inside_the_same_namespace(self):
        executable = Path.home() / '.opencode/bin/opencode'
        if not executable.is_file():
            self.skipTest('Local OpenCode CLI is not installed')
        request = dict(self.request(), executable=str(executable))
        result = subprocess.run(driver.sandbox_command(request, [str(executable), '--version']),
                                text=True, capture_output=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertRegex(result.stdout.strip(), r'^\d+\.\d+\.\d+$')

    def test_unavailable_executable_does_not_create_a_run(self):
        with self.assertRaisesRegex(ValueError, 'OpenCode 未安装'):
            driver.dispatch(dict(self.request(), executable=str(self.root / 'missing')))
        self.assertFalse((self.root / 'harness/runs').exists())
        self.observe(('OC06', 'Ready'))


if __name__ == '__main__':
    unittest.main()
