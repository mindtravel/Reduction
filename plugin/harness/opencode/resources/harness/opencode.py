"""Persistent, independently supervised OpenCode sessions. No Company ledger access."""
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time
import uuid

SUPERVISORS = {}


def save(path, value):
    temporary = path.with_name(path.name + '.tmp-' + uuid.uuid4().hex)
    with temporary.open('x', encoding='utf-8') as output:
        json.dump(value, output, ensure_ascii=False)
        output.flush()
        os.fsync(output.fileno())
    os.replace(temporary, path)


def identity(pid):
    try:
        stat = Path('/proc', str(pid), 'stat').read_text()
        fields = stat[stat.rfind(')') + 2:].split()
        return fields[19] if fields[0] != 'Z' else None
    except (FileNotFoundError, ProcessLookupError):
        return None


def alive(process):
    return bool(process and identity(process['pid']) == process['start'])


def process_identity(pid):
    return {'pid': pid, 'start': identity(pid)}


def terminate(process):
    if not alive(process):
        return
    os.killpg(process['pid'], signal.SIGTERM)
    deadline = time.monotonic() + 3
    while alive(process) and time.monotonic() < deadline:
        time.sleep(0.05)
    if alive(process):
        os.killpg(process['pid'], signal.SIGKILL)


def local_path(value):
    if re.match(r'^[A-Za-z]:[\\/]', value):
        value = subprocess.check_output(['wslpath', '-a', value], text=True).strip()
    path = Path(value).expanduser()
    if not path.is_absolute():
        raise ValueError('OpenCode 目录须为绝对路径')
    return path.resolve()


def permission(writable, excluded):
    # OpenCode applies these rules to every native tool and denies interactive prompts.
    read = {'*': 'allow'}
    edit = {'*': 'allow' if writable else 'deny'}
    for path in excluded:
        read[path] = 'deny'
        read[path + '/**'] = 'deny'
        edit[path] = 'deny'
        edit[path + '/**'] = 'deny'
    return {'*': 'deny', 'read': read, 'glob': 'allow', 'grep': 'allow',
            'list': 'allow', 'edit': edit, 'bash': 'allow' if writable and not excluded else 'deny',
            'external_directory': 'deny', 'question': 'deny', 'task': 'deny'}


def sandbox_command(request, command):
    bubblewrap = shutil.which('bwrap')
    if not bubblewrap:
        raise RuntimeError('OpenCode 执行端缺少 Bubblewrap，无法应用目录授权')
    arguments = [bubblewrap, '--unshare-all', '--share-net', '--die-with-parent', '--new-session',
                 '--unshare-user', '--disable-userns', '--cap-drop', 'ALL',
                 '--dev', '/dev', '--proc', '/proc', '--tmpfs', '/tmp']
    for path in ('/usr', '/etc', '/bin', '/sbin', '/lib', '/lib64'):
        source = Path(path)
        if source.is_symlink():
            arguments.extend(['--symlink', os.readlink(source), path])
        elif source.is_dir():
            arguments.extend(['--ro-bind', path, path])
    home = Path.home()
    config = Path(os.environ.get('XDG_CONFIG_HOME', str(home / '.config'))) / 'opencode'
    if config.is_dir():
        arguments.extend(['--ro-bind', str(config), str(config)])
    for key, fallback in [('XDG_DATA_HOME', home / '.local/share'),
                          ('XDG_CACHE_HOME', home / '.cache'), ('XDG_STATE_HOME', home / '.local/state')]:
        directory = Path(os.environ.get(key, str(fallback))) / 'opencode'
        directory.mkdir(parents=True, exist_ok=True)
        arguments.extend(['--bind', str(directory), str(directory)])
    arguments.extend(['--ro-bind', request['executable'], request['executable']])
    arguments.extend(['--bind' if request['write'] else '--ro-bind', request['directory'], request['directory']])
    for path in request['excluded']:
        if Path(path).is_dir():
            arguments.extend(['--tmpfs', path, '--remount-ro', path])
        elif Path(path).exists():
            arguments.extend(['--ro-bind', '/dev/null', path])
    return arguments + ['--remount-ro', '/', '--chdir', request['directory'], '--'] + command


def read_events(folder):
    output = []
    failed = False
    session = ''
    event_file = folder / 'events.jsonl'
    if event_file.exists():
        for line in event_file.read_text(encoding='utf-8', errors='replace').splitlines():
            try:
                event = json.loads(line)
            except ValueError:
                continue
            session = event.get('sessionID') or event.get('part', {}).get('sessionID') or session
            if event.get('type') == 'text':
                output.append(event.get('part', {}).get('text', ''))
            elif event.get('type') == 'error':
                failed = True
                output.append(json.dumps(event.get('error', event), ensure_ascii=False))
    if session:
        save(folder / 'session.json', {'session': session})
    return '\n'.join(output), session, failed


def worker(folder):
    ready_until = time.monotonic() + 5
    while not (folder / 'ready').exists():
        if time.monotonic() >= ready_until:
            return
        time.sleep(0.02)
    request = json.loads((folder / 'request.json').read_text(encoding='utf-8'))
    record = json.loads((folder / 'state.json').read_text(encoding='utf-8'))
    record['worker'] = process_identity(os.getpid())
    record['status'] = 'starting'
    save(folder / 'state.json', record)
    child = None
    try:
        if (folder / 'cancel').exists():
            record['status'] = 'cancelled'
            return
        environment = os.environ.copy()
        environment['OPENCODE_CONFIG_CONTENT'] = json.dumps({
            'permission': permission(request['write'], request['excluded']),
            'autoupdate': False, 'share': 'disabled',
        })
        command = [request['executable'], 'run', '--pure', '--format', 'json',
                   '--dir', request['directory'], '--agent', 'build' if request['write'] else 'plan']
        if request.get('session'):
            command.extend(['--session', request['session']])
        with (folder / 'events.jsonl').open('wb') as events, (folder / 'stderr.txt').open('wb') as errors:
            child = subprocess.Popen(sandbox_command(request, command), cwd=request['directory'], env=environment,
                                     stdin=subprocess.PIPE, stdout=events, stderr=errors, start_new_session=True)
            record.update(status='running', process=process_identity(child.pid))
            save(folder / 'state.json', record)
            child.stdin.write(request['prompt'].encode('utf-8'))
            child.stdin.close()
            deadline = time.monotonic() + request['timeout']
            while child.poll() is None:
                if (folder / 'cancel').exists() or time.monotonic() >= deadline:
                    record['status'] = 'cancelled' if (folder / 'cancel').exists() else 'timed_out'
                    terminate(record['process'])
                    break
                time.sleep(0.2)
            record['exit'] = child.wait()
            if record['status'] == 'running':
                record['status'] = 'done' if child.returncode == 0 else 'failed'
    except Exception as error:
        record.update(status='failed', error=str(error))
    finally:
        if child is not None and child.poll() is None:
            terminate(record.get('process'))
            child.wait()
        record['ended'] = int(time.time() * 1000)
        _, _, failed = read_events(folder)
        if failed and record['status'] == 'done':
            record['status'] = 'failed'
        save(folder / 'state.json', record)


def run_folder(root, run):
    if str(uuid.UUID(run)) != run:
        raise ValueError('OpenCode 运行编号无效')
    folder = root / 'runs' / run
    if not (folder / 'state.json').is_file():
        raise ValueError('找不到这个 OpenCode 运行')
    return folder


def state(folder):
    record = json.loads((folder / 'state.json').read_text(encoding='utf-8'))
    if record['status'] in ('starting', 'running') and not alive(record.get('worker')):
        if record['status'] == 'starting' and int(time.time() * 1000) - record['started'] < 5000:
            return record
        if alive(record.get('process')):
            record['status'] = 'stopping'
            terminate(record['process'])
        record['status'] = 'interrupted'
        record['error'] = 'OpenCode 监督进程已结束，本次执行未确认成功'
        save(folder / 'state.json', record)
    return record


def inspect(folder, offset=0):
    record = state(folder)
    content, session, failed_event = read_events(folder)
    if not session and (folder / 'session.json').is_file():
        session = json.loads((folder / 'session.json').read_text(encoding='utf-8'))['session']
    session = session or record.get('session', '')
    if type(offset) is not int or not 0 <= offset <= len(content):
        raise ValueError('OpenCode 结果续读位置无效')
    result = {key: record[key] for key in ('run', 'status', 'directory', 'write', 'started')}
    result.update(session=session, output=content[offset:offset + 12000])
    if failed_event and result['status'] == 'done':
        result['status'] = 'failed'
    for key in ('exit', 'ended', 'error'):
        if key in record:
            result[key] = record[key]
    if offset + 12000 < len(content):
        result['nextOffset'] = offset + 12000
    if record['status'] in ('failed', 'interrupted', 'timed_out'):
        errors = folder / 'stderr.txt'
        if errors.exists():
            result['diagnostic'] = errors.read_text(encoding='utf-8', errors='replace')[-4000:]
    return result


def stop(folder):
    (folder / 'cancel').touch(exist_ok=True)
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        result = inspect(folder)
        if result['status'] not in ('starting', 'running', 'stopping'):
            return result
        time.sleep(0.1)
    raise RuntimeError('OpenCode 尚未确认停止，请继续查询同一个运行编号')


def dispatch(request):
    for run, process in list(SUPERVISORS.items()):
        if process.poll() is not None:
            del SUPERVISORS[run]
    root = local_path(request['root'])
    root.mkdir(parents=True, exist_ok=True)
    with (root / 'control.lock').open('a') as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        action = request['action']
        if action == 'stop_all':
            return {'runs': [stop(folder) for folder in (root / 'runs').glob('*')
                             if (folder / 'state.json').is_file() and state(folder)['status'] in ('starting', 'running')]}
        if action == 'start':
            executable = request.get('executable') or shutil.which('opencode')
            if not executable:
                candidate = Path.home() / '.opencode/bin/opencode'
                if candidate.is_file():
                    executable = str(candidate)
            if not executable or not Path(executable).is_file():
                raise ValueError('OpenCode 未安装，请安装 OpenCode CLI 或设置 REDUCTION_OPENCODE_EXECUTABLE')
            run = request['request']
            if str(uuid.UUID(run)) != run:
                raise ValueError('OpenCode 请求编号无效')
            folder = root / 'runs' / run
            directory = local_path(request['directory'])
            if folder.exists():
                saved = json.loads((folder / 'request.json').read_text(encoding='utf-8'))
                if any(saved.get(key) != request.get(key) for key in ('prompt', 'write', 'session', 'timeout')) or saved['directory'] != str(directory):
                    raise ValueError('同一个 OpenCode 请求编号不能用于不同任务')
                return inspect(folder)
            if not directory.is_dir():
                raise ValueError('OpenCode 授权目录不可用')
            request = dict(request, executable=str(executable), directory=str(directory),
                           excluded=[str(local_path(p)) for p in request.get('excluded', [])])
            if request.get('session'):
                for previous in (root / 'runs').glob('*'):
                    saved = json.loads((previous / 'request.json').read_text(encoding='utf-8'))
                    previous_state = inspect(previous)
                    if request['session'] in (saved.get('session'), previous_state.get('session')):
                        if saved['directory'] != str(directory):
                            raise ValueError('已有 OpenCode 会话只能在原授权目录中续办')
                        if previous_state['status'] in ('starting', 'running', 'stopping'):
                            raise ValueError('这个 OpenCode 会话已有运行，请先查询或停止原运行')
            folder.mkdir(parents=True)
            save(folder / 'request.json', request)
            record = {'run': run, 'status': 'starting', 'directory': str(directory), 'write': request['write'],
                      'started': int(time.time() * 1000), 'session': request.get('session', '')}
            save(folder / 'state.json', record)
            driver = folder / 'driver.py'
            with driver.open('x', encoding='utf-8') as script:
                script.write(request['driver'])
                script.flush()
                os.fsync(script.fileno())
            process = subprocess.Popen([sys.executable, '-I', str(driver), 'worker', str(folder)],
                                       stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                       start_new_session=True)
            SUPERVISORS[run] = process
            record['worker'] = process_identity(process.pid)
            save(folder / 'state.json', record)
            (folder / 'ready').touch()
            return {'run': run, 'status': 'starting', 'directory': str(directory), 'write': request['write']}
        folder = run_folder(root, request['run'])
        if action == 'status':
            return inspect(folder, request.get('offset', 0))
        if action == 'stop':
            return stop(folder)
        raise ValueError('未知的 OpenCode 操作')


if __name__ == '__main__':
    if len(sys.argv) == 3 and sys.argv[1] == 'worker':
        worker(Path(sys.argv[2]))
    else:
        try:
            print(json.dumps(dispatch(json.load(sys.stdin)), ensure_ascii=False))
        except Exception as error:
            print(json.dumps({'error': str(error)}, ensure_ascii=False))
            sys.exit(1)
