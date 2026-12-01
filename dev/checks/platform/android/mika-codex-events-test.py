import importlib.util
import json
from pathlib import Path
import tempfile
import types
import unittest
from unittest.mock import patch

MODULE = importlib.util.spec_from_file_location("mika_codex", Path(__file__).with_name("mika-codex.py"))
adapter = importlib.util.module_from_spec(MODULE)
MODULE.loader.exec_module(adapter)

class PlannerEvents(unittest.TestCase):
    def run_events(self, events):
        with tempfile.TemporaryDirectory() as work:
            planner = adapter.Planner(types.SimpleNamespace(codex="codex", phone_ui_only=True, work_dir=Path(work), model="test", effort="low"))
            output = b"\n".join(json.dumps(event).encode() for event in events)
            with patch.object(planner, "invoke", return_value=(0,output)):
                return planner.run({"messages":[{"role":"user","content":"Return READY."}]},{},lambda: None)

    @staticmethod
    def complete():
        return [{"type":"item.completed","item":{"type":"agent_message","text":json.dumps({"text":"READY","calls":[]})}},
                {"type":"turn.completed","usage":{"input_tokens":1,"output_tokens":1}}]

    def test_recovered_transport_accepts_final_message(self):
        diagnostics = [{"type":"error","message":"Reconnecting..."},{"type":"item.completed","item":{"type":"error","message":"Falling back from WebSockets to HTTPS transport."}}]
        result, usage = self.run_events(diagnostics+self.complete())
        self.assertEqual(result["content"],"READY")
        self.assertEqual(usage["total_tokens"],2)

    def test_diagnostic_alone_cannot_claim_completion(self):
        with self.assertRaises(adapter.BackendError):
            self.run_events([{"type":"item.completed","item":{"type":"error","message":"unavailable"}}])

    def test_host_command_rejected_even_before_valid_completion(self):
        with self.assertRaisesRegex(adapter.BackendError,"host action"):
            self.run_events([{"type":"item.completed","item":{"type":"command_execution"}}]+self.complete())

if __name__=="__main__":unittest.main()
