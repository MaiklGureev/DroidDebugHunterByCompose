"""Exercise the probe deadline without Frida, Android, or a network connection."""
import importlib.util
from pathlib import Path
import sys
import threading
import types
import unittest
from unittest.mock import patch


class Cancelled(Exception):
    pass


class FridaProbeTest(unittest.TestCase):
    def load_probe(self, query):
        self.cancelled = threading.Event()
        owner = self

        class Cancellable:
            def __enter__(self):
                owner.active = True
                return self

            def __exit__(self, *args):
                owner.active = False

            def cancel(self):
                owner.cancelled.set()

        def parameters():
            self.assertTrue(self.active)
            return query()

        device = types.SimpleNamespace(query_system_parameters=parameters)
        manager = types.SimpleNamespace(add_remote_device=lambda _: device)
        frida = types.SimpleNamespace(Cancellable=Cancellable, get_device_manager=lambda: manager)
        path = Path(__file__).resolve().parents[1] / 'src/main/resources/runtime/agents/frida_probe.py'
        spec = importlib.util.spec_from_file_location('frida_probe', path)
        module = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, frida=frida):
            spec.loader.exec_module(module)
        return module

    def test_blocked_native_handshake_is_cancelled(self):
        def blocked():
            self.assertTrue(self.cancelled.wait(2), 'probe did not cancel its native operation')
            raise Cancelled()
        probe = self.load_probe(blocked)
        with patch.object(sys, 'argv', ['probe', '127.0.0.1:1']):
            with self.assertRaises(Cancelled):
                probe.main(timeout=0.05)
        self.assertFalse(self.active)

    def test_success_cancels_the_deadline_timer(self):
        probe = self.load_probe(lambda: {'arch': 'x64'})
        with patch.object(sys, 'argv', ['probe', '127.0.0.1:1']):
            self.assertEqual({'arch': 'x86_64'}, probe.main(timeout=0.05))
        self.assertFalse(self.cancelled.wait(0.1), 'timer fired after successful handshake')


if __name__ == '__main__':
    unittest.main()
