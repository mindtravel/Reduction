"""Portable contract tests with real Git indexes, worktrees, and files."""
import concurrent.futures
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = next(parent for parent in Path(__file__).resolve().parents if (parent / 'settings.gradle.kts').is_file()) / "archive/plugin/harness/legacy/node/resources/harness/project_workspace.py"
spec = importlib.util.spec_from_file_location("workspace_host",SCRIPT)
host = importlib.util.module_from_spec(spec)
spec.loader.exec_module(host)


class WorkspaceContract(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        lock_key = "REDUCTION_WORKSPACE_LOCK_DIR"
        if lock_key in os.environ:
            self.addCleanup(os.environ.__setitem__, lock_key, os.environ[lock_key])
        else:
            self.addCleanup(os.environ.pop, lock_key, None)
        os.environ[lock_key] = str(self.root / "locks")
        self.project = self.root / "带 空格的 project"
        self.project.mkdir()
        self.work = self.root / "agents" / "attempt-A"
        self.git("init","-q")
        self.git("config","core.autocrlf","false")
        for name,value in {"changed":"committed\n","remove":"please remove","nested/readonly":"protected",
                           ".gitignore":"private.*\nbuild/\n"}.items():
            self.put(self.project/name,value)
        self.git("add","--all")
        self.git("-c","user.name=Test","-c","user.email=test@localhost","commit","-qm","setup")
        self.put(self.project/"changed","staged contents\n")
        self.git("add","changed")
        self.put(self.project/"changed","human working copy\n")
        self.put(self.project/"untracked","a note\n")
        self.put(self.project/"private.env","private data")
        self.sha = self.git("rev-parse","HEAD")
        self.index = (self.project/".git/index").read_bytes()
        self.grants = [{"path":str(self.project),"writable":True},
                       {"path":str(self.project/"nested"),"writable":False}]
        self.scope = ["changed:1-2","remove","new"]

    @staticmethod
    def put(p,value):
        p.parent.mkdir(parents=True,exist_ok=True)
        p.write_bytes(value.encode())

    def git(self,*args):
        return subprocess.check_output(["git","-C",str(self.project),*args]).decode().strip()

    def request(self,op,**args):
        return dict(op=op,project=str(self.project),workspace=str(self.work),scope=self.scope,grants=self.grants,excludedDirectories=[],**args)

    def call(self,op,ok=True,**args):
        res=subprocess.run([sys.executable,str(SCRIPT)],input=json.dumps(self.request(op,**args)),
                           capture_output=True,text=True,timeout=45,check=True)
        out=json.loads(res.stdout)
        self.assertEqual(ok,out["ok"],out)
        return out

    def test_410_globs_are_frozen_before_checkout_and_checked_against_grants(self):
        self.put(self.project/"platform/android/model/PersonalLog.kt", "one")
        self.put(self.project/"ChatController.kt", "two")
        self.put(self.project/"platform/android/ChatController.java", "three")
        self.scope = ["**/PersonalLog.*", "**/ChatController.*", "explicit-new"]
        result = self.call("resolve_scope")
        self.assertFalse(self.work.parent.exists())
        self.assertEqual(["ChatController.kt", "platform/android/ChatController.java", "platform/android/model/PersonalLog.kt", "explicit-new"],
                         result["files"])
        self.put(self.project/"nested/PersonalLog.conf", "read only")
        self.assertEqual("SCOPE_NOT_WRITABLE", self.call("resolve_scope", False)["reason"])
        self.scope = result["files"]
        self.call("prepare")
        self.put(self.work/"nested/PersonalLog.conf", "forbidden")
        self.assertIn("scope", self.call("seal", False)["message"])

    def test_scope_patterns_reject_traversal_ignored_files_and_empty_matches(self):
        self.scope = ["**/private.*"]
        self.assertEqual("SCOPE_PATTERN_EMPTY", self.call("resolve_scope", False)["reason"])
        self.scope = ["../**/secret"]
        self.assertFalse(self.call("resolve_scope", False)["ok"])
        self.assertFalse(self.work.parent.exists())

    def test_612_git_metadata_is_routed_before_creating_any_checkout(self):
        self.scope = [".git/index", ".git/refs"]
        for op in ("resolve_scope", "prepare"):
            problem = self.call(op, False)
            self.assertEqual("GIT_METADATA_SCOPE_DENIED", problem["reason"])
            self.assertEqual("Upstream", problem["route"])
        self.assertEqual(self.index, (self.project/".git/index").read_bytes())
        self.assertFalse(self.work.parent.exists())

    def test_dirty_baseline_and_reviewed_scope(self):
        self.call("prepare")
        self.assertEqual((self.work/"changed").read_bytes(),b"human working copy\n")
        self.assertEqual((self.work/"untracked").read_bytes(),b"a note\n")
        self.assertFalse((self.work/"private.env").exists())
        self.assertEqual(subprocess.check_output(["git","-C",str(self.work),"status","--porcelain"]),"".encode())
        self.assertEqual(subprocess.check_output(["git","-C",str(self.work),"remote"]),b"")
        self.assertFalse((self.work/".git/objects/info/alternates").exists())
        self.put(self.work/"changed","candidate\n")
        self.put(self.work/"new/sub","new!")
        (self.work/"remove").unlink()
        self.put(self.work/"build/log","temporary")
        sealed=self.call("seal")
        self.assertEqual(sealed["files"],["changed","new/sub","remove"])
        self.assertEqual(sealed["seal"],self.call("seal")["seal"])
        self.assertFalse((self.project/"new").exists())
        self.put(self.project/"untracked","concurrent, unrelated")
        self.call("merge",seal="forged",ok=False)
        applied=self.call("merge",seal=sealed["seal"])
        self.assertEqual(applied["cleanup"],"cleaned",applied)
        self.assertFalse(self.work.exists())
        self.assertFalse((self.work.parent/".reduction-attempt-A/blobs").exists())
        self.assertEqual((self.project/"changed").read_bytes(),b"candidate\n")
        self.assertEqual((self.project/"new/sub").read_bytes(),b"new!")
        self.assertFalse((self.project/"remove").exists())
        self.assertEqual((self.project/"untracked").read_bytes(),b"concurrent, unrelated")
        self.assertEqual((self.project/".git/index").read_bytes(),self.index)
        self.assertEqual(self.git("rev-parse","HEAD"),self.sha)
        self.put(self.project/"changed","user edits after merge")
        self.assertEqual(self.call("merge",seal=sealed["seal"])["message"],"already_merged")
        self.assertEqual((self.project/"changed").read_bytes(),b"user edits after merge")

    def test_scope_current_grants_and_tampering(self):
        self.call("prepare")
        self.put(self.work/"outside","bad")
        self.assertIn("scope",self.call("seal",False)["message"])
        (self.work/"outside").unlink()
        self.put(self.work/"changed","ok")
        s=self.call("seal")["seal"]
        self.grants[0]["writable"]=False
        self.assertIn("Read-only",self.call("merge",False,seal=s)["message"])
        self.grants[0]["writable"]=True
        self.put(self.work/"changed","altered after review")
        self.assertIn("seal",self.call("merge",False,seal=s)["message"])
        self.assertEqual((self.project/"changed").read_bytes(),b"human working copy\n")

    def test_nested_read_only_grant_under_whole_project(self):
        self.scope=[str(self.project)]
        self.call("prepare")
        self.put(self.work/"nested/readonly","not authorized")
        self.assertIn("Read-only",self.call("seal",False)["message"])
        self.grants[-1]["writable"]=True
        self.assertIn("Read-only",self.call("seal",False)["message"])

    def test_checkout_and_repository_identity_checked_after_restart(self):
        self.call("prepare")
        self.put(self.work/"changed","candidate")
        seal=self.call("seal")["seal"]
        backup=self.work.with_name("previous")
        self.work.rename(backup)
        self.work.mkdir()
        self.assertIn("Checkout was replaced",self.call("merge",False,seal=seal)["message"])
        self.work.rmdir()
        backup.rename(self.work)
        (self.project/".git").rename(self.project/".old-git")
        self.git("init","-q")
        self.assertIn("identity changed",self.call("merge",False,seal=seal)["message"])

    def test_git_filters_and_hooks_in_worker_checkout_are_never_invoked_by_host(self):
        self.call("prepare")
        self.put(self.work/"changed","candidate")
        self.put(self.work/".git/config",'[invalid broken syntax')
        s=self.call("seal")["seal"]
        self.call("merge",seal=s)
        self.assertEqual((self.project/"changed").read_bytes(),b"candidate")

    def test_symlink_or_junction_cannot_redirect_scope_on_merge(self):
        self.call("prepare")
        self.put(self.work/"new/file","candidate")
        s=self.call("seal")["seal"]
        outside=self.root/"outside"; outside.mkdir()
        if os.name=="nt":
            subprocess.run(["cmd.exe","/d","/c","mklink","/j",str(self.project/"new"),str(outside)],
                           capture_output=True,check=True)
        else:
            os.symlink(outside,self.project/"new",target_is_directory=True)
        self.assertIn("Linked path",self.call("merge",False,seal=s)["message"])
        self.assertFalse((outside/"file").exists())

    def test_multiple_attempts_one_conflict_preserves_human_edits(self):
        self.call("prepare")
        self.put(self.work/"changed","attempt A")
        self.put(self.work/"new","attempt A second effect")
        first=self.call("seal")["seal"]
        second=self.root/"alternate-root"/"attempt-B"
        req=self.request("prepare");req["workspace"]=str(second)
        host.run(req)
        self.put(second/"changed","attempt B")
        req["op"]="seal";second_seal=host.run(req)["seal"]
        req.update(op="merge",seal=second_seal)
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
            futures=[executor.submit(self.call_merge_request,r) for r in [self.request("merge",seal=first),req]]
            results=[f.result() for f in futures]
        self.assertEqual(sum(result["ok"] for result in results),1,results)
        self.assertEqual((self.project/"new").exists(),results[0]["ok"])
        self.assertEqual((self.project/"changed").read_bytes(),b"attempt A" if results[0]["ok"] else b"attempt B")

    @staticmethod
    def call_merge_request(req):
        result=subprocess.run([sys.executable,str(SCRIPT)],input=json.dumps(req),text=True,capture_output=True,check=True)
        return json.loads(result.stdout)

    def test_batch_conflict_checked_before_publishing_any_file(self):
        self.call("prepare")
        self.put(self.work/"changed","candidate")
        self.put(self.work/"new","new")
        s=self.call("seal")["seal"]
        self.put(self.project/"new","human version")
        self.assertIn("conflict",self.call("merge",False,seal=s)["message"].lower())
        self.assertEqual((self.project/"changed").read_bytes(),b"human working copy\n")
        self.assertEqual((self.project/"new").read_bytes(),b"human version")

    def test_partial_failure_rolls_back_and_retries(self):
        self.call("prepare")
        self.put(self.work/"changed","candidate")
        self.put(self.work/"new","new")
        s=self.call("seal")["seal"]
        publish=host.create_no_replace
        def fail_once(src,dst):
            if dst==self.project/"new":
                raise OSError("simulated failure")
            publish(src,dst)
        with patch.object(host,"create_no_replace",fail_once):
            with self.assertRaisesRegex(OSError,"simulated"):
                host.run(self.request("merge",seal=s))
        self.assertEqual((self.project/"changed").read_bytes(),b"human working copy\n")
        self.assertFalse((self.project/"new").exists())
        self.call("merge",seal=s)

    def test_restart_between_file_installs_resumes_same_seal(self):
        self.call("prepare")
        self.put(self.work/"changed","candidate")
        self.put(self.work/"new","new")
        s=self.call("seal")["seal"]
        # A process stop (rather than a handled filesystem exception) deliberately leaves the WAL.
        count=0
        def stop(_):
            nonlocal count
            count+=1
            if count==1: raise KeyboardInterrupt()
        with patch.object(host,"sync_directory",stop):
            with self.assertRaises(KeyboardInterrupt):
                host.run(self.request("merge",seal=s))
        self.assertEqual((self.project/"changed").read_bytes(),b"candidate")
        self.call("merge",seal=s)
        self.assertEqual((self.project/"new").read_bytes(),b"new")

    def test_prepare_restarts_after_interrupted_host_snapshot(self):
        with patch.object(host,"put_blob",side_effect=KeyboardInterrupt("stopped during preparation")):
            with self.assertRaises(KeyboardInterrupt):
                host.run(self.request("prepare"))
        self.assertFalse(self.work.exists())
        self.call("prepare")
        self.assertEqual((self.work/"changed").read_bytes(),b"human working copy\n")

    def test_external_create_winning_publication_is_never_retracted(self):
        self.call("prepare")
        self.put(self.work/"new","same text")
        seal=self.call("seal")["seal"]
        original=host.create_no_replace
        def race(src,dst):
            if dst==self.project/"new":
                self.put(dst,"same text")
            original(src,dst)
        with patch.object(host,"create_no_replace",race):
            with self.assertRaises(FileExistsError):
                host.run(self.request("merge",seal=seal))
        self.assertEqual((self.project/"new").read_text(),"same text")

    def test_link_to_private_file_and_metadata_are_refused(self):
        self.call("prepare")
        os.link(self.project/"private.env",self.work/"new")
        self.assertIn("regular file",self.call("seal",False)["message"])
        (self.work/"new").unlink()
        self.put(self.work/"new/.git/config","fake")
        self.assertIn("Invalid project filename",self.call("seal",False)["message"])

    def test_subdirectory_fallback_is_structured_and_leaves_no_attempt(self):
        self.project=self.project/"nested"
        out=self.call("prepare",False)
        self.assertTrue(out["notProject"])
        self.assertFalse(self.work.exists())


if __name__=="__main__":
    unittest.main()
