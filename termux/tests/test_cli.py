import importlib.machinery
import importlib.util
import io
import os
import stat
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch


SCRIPT = Path(__file__).resolve().parents[1] / 'usb-serial'
loader = importlib.machinery.SourceFileLoader('usb_serial', str(SCRIPT))
spec = importlib.util.spec_from_loader(loader.name, loader)
if spec is None:
    raise RuntimeError('Cannot load usb-serial source')
cli = importlib.util.module_from_spec(spec)
loader.exec_module(cli)


class Commands(unittest.TestCase):
    def test_default_open_uses_null_selector_zero_port_and_no_control_bytes(self):
        self.assertEqual(cli.bridge_args(cli.parse_args(['open']), 10997),
                         ['10997', 'open', '', '0', '115200', 'false'])

    def test_list_has_no_serial_options(self):
        self.assertEqual(cli.bridge_args(cli.parse_args(['list']), 10997), ['10997', 'list'])

    def test_explicit_values_keep_exact_device_name(self):
        actual = cli.bridge_args(cli.parse_args([
            'open', '--device', 'opaque  / usb', '--port', '2', '--baud', '9600', '--wake', '--escape',
        ]), 10997)
        self.assertEqual(actual, ['10997', 'open', 'opaque  / usb', '2', '9600', 'true'])

    def test_escape_requires_a_terminal_before_reading_metadata(self):
        with patch.object(cli.sys.stdin, 'isatty', return_value=False), \
                patch.object(cli, 'installed_uid') as metadata, redirect_stderr(io.StringIO()) as error:
            self.assertEqual(cli.main(['open', '--escape']), 2)
        metadata.assert_not_called()
        self.assertIn('requires a terminal', error.getvalue())

    def test_miniterm_selects_local_keyboard_mode_without_enabling_wake(self):
        actual = cli.bridge_args(cli.parse_args([
            'open', '--miniterm', '--escape', '--device', '/dev/bus/usb/010/011', '--port', '1', '--baud', '9600',
        ]), 10997)
        self.assertEqual(actual, ['10997', 'open', '/dev/bus/usb/010/011', '1', '9600', 'false', 'miniterm'])

    def test_miniterm_requires_a_terminal_before_reading_metadata(self):
        with patch.object(cli.sys.stdin, 'isatty', return_value=False), \
                patch.object(cli, 'installed_uid') as metadata, redirect_stderr(io.StringIO()) as error:
            self.assertEqual(cli.main(['open', '--miniterm']), 2)
        metadata.assert_not_called()
        self.assertIn('--miniterm requires a terminal', error.getvalue())

    def test_ble_arguments_send_only_canonical_address_and_optional_keyboard_mode(self):
        args = ['ble', '--device', '02:a1:B2:c3:D4:e5']
        raw = ['10997', 'ble', '02:A1:B2:C3:D4:E5']
        self.assertEqual(cli.bridge_args(cli.parse_args(args), 10997), raw)
        self.assertEqual(cli.bridge_args(cli.parse_args(args + ['--miniterm', '--escape']), 10997),
                         raw + ['miniterm'])

    def test_ble_requires_an_explicit_address_and_rejects_usb_options(self):
        target = ['ble', '--device', '02:A1:B2:C3:D4:E5']
        for args in (['ble'], ['ble', '--device', '02:A1:B2:C3:D4'],
                     ['ble', '--device', '02:A1:B2:C3:D4:EG'],
                     ['ble', '--device', ' 02:A1:B2:C3:D4:E5'],
                     ['ble', '--device', '02-A1-B2-C3-D4-E5'],
                     target + ['--wake'], target + ['--port', '1'], target + ['--baud', '9600']):
            with self.subTest(args=args), redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as err:
                cli.parse_args(args)
            self.assertEqual(err.exception.code, 2)

    def test_ble_interactive_options_require_a_terminal_before_reading_metadata(self):
        for flag in ('--miniterm', '--escape'):
            with self.subTest(flag=flag), patch.object(cli.sys.stdin, 'isatty', return_value=False), \
                    patch.object(cli, 'installed_uid') as metadata, redirect_stderr(io.StringIO()) as error:
                self.assertEqual(cli.main(['ble', '--device', '02:A1:B2:C3:D4:E5', flag]), 2)
            metadata.assert_not_called()
            self.assertIn(f'{flag} requires a terminal', error.getvalue())

    def test_invalid_parameters_do_not_reach_the_bridge(self):
        for args in ([], ['list', '--wake'], ['open', '--ba', '9600'],
                     ['open', '--device', ''], ['open', '--port', '-1'],
                     ['open', '--baud', '0'], ['open', '--baud', '2147483648']):
            with self.subTest(args=args), redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as err:
                cli.parse_args(args)
            self.assertEqual(err.exception.code, 2)


class Doctor(unittest.TestCase):
    HEADER = 'DEVICE\tPORT\tVID:PID\tUSB-GRANTED\tLABEL\n'

    def run_doctor(self, returncode, stdout='', stderr=''):
        owned = SimpleNamespace(st_mode=stat.S_IFREG | 0o400, st_uid=10996)
        result = subprocess.CompletedProcess(['app_process'], returncode, stdout, stderr)
        with patch.object(cli, 'installed_uid', return_value=10997), \
             patch.object(cli.os, 'geteuid', return_value=10996, create=True), \
             patch.object(Path, 'lstat', return_value=owned), \
             patch.object(cli.subprocess, 'run', return_value=result) as runner, \
             redirect_stdout(io.StringIO()) as out, redirect_stderr(io.StringIO()) as err:
            code = cli.main(['doctor'])
        self.assertEqual(runner.call_args.args[0][-2:], ['10997', 'list'])
        self.assertTrue(runner.call_args.kwargs['capture_output'])
        self.assertEqual(runner.call_args.kwargs['stdin'], subprocess.DEVNULL)
        return code, out.getvalue(), err.getvalue()

    def test_no_ports_explains_usb_host_connection(self):
        code, out, _ = self.run_doctor(0, self.HEADER)
        self.assertEqual(code, 1)
        self.assertIn('No candidate serial ports', out)
        self.assertIn('OTG', out)

    def test_ungranted_port_explains_both_android_steps(self):
        code, out, _ = self.run_doctor(0, self.HEADER + '/dev/bus/usb/001/002\t0\t303a:1001\tno\tUSB\n')
        self.assertEqual(code, 1)
        self.assertIn('Request USB access', out)
        self.assertIn('Enable port', out)

    def test_granted_port_does_not_claim_the_stream_is_open(self):
        code, out, _ = self.run_doctor(0, self.HEADER + '/dev/bus/usb/001/002\t0\t303a:1001\tyes\tUSB\n')
        self.assertEqual(code, 0)
        self.assertIn('1 candidate port', out)
        self.assertIn('No port was opened', out)
        self.assertIn('not verified', out)

    def test_broker_error_surfaces_recovery_without_claiming_success(self):
        code, out, err = self.run_doctor(1, stderr='usb-serial: Approve Termux in USB Serial Bridge, then retry.\n')
        self.assertEqual(code, 1)
        self.assertNotIn('Broker reachable', out)
        self.assertIn('Approve Termux', err)

    def test_malformed_rows_do_not_claim_a_healthy_broker_list(self):
        code, out, err = self.run_doctor(0, self.HEADER + 'malformed row\n')
        self.assertEqual(code, 1)
        self.assertNotIn('Broker reachable', out)
        self.assertIn('unrecognized', err)


class Metadata(unittest.TestCase):
    def test_uid_is_distinct_and_from_the_same_android_profile(self):
        self.assertEqual(cli.parse_uid(b'210997\n', 210996), 210997)
        for invalid in (b'1000\n', b'210996\n', b'2110000\n', b'110997\n',
                        b'0210997\n', b'210997\r\n', b'210997\n\n', b'210997', b'2147483648\n'):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                cli.parse_uid(invalid, 210996)


@unittest.skipUnless(os.name == 'posix', 'requires a POSIX controlling terminal')
class Terminal(unittest.TestCase):
    def test_raw_tty_preserves_backspace_repaint_line_endings_and_utf8(self):
        if sys.platform == 'win32':
            return  # The class is skipped on Windows; narrow the platform for type checkers.
        import select
        import termios

        master, terminal = os.openpty()
        self.addCleanup(os.close, master)
        self.addCleanup(os.close, terminal)
        before = termios.tcgetattr(terminal)

        def receive(fd, size):
            data = bytearray()
            while len(data) < size:
                self.assertTrue(select.select([fd], [], [], 2)[0], 'PTY stalled')
                data.extend(os.read(fd, size - len(data)))
            return bytes(data)

        keys = b'X\x08Q\x7f\r\x03\x1c\x1a\x11\x13\x04\x1b[3~'
        display = b'\x1b[1D\x1b[J\r\n' + '中'.encode('utf-8')
        for escape in (False, True):
            with self.subTest(escape=escape), cli.raw_terminal(terminal, escape=escape):
                sent = keys if escape else keys + b'\x1d'
                os.write(master, sent)
                self.assertEqual(receive(terminal, len(sent)), sent)
                self.assertFalse(select.select([master], [], [], 0)[0], 'keystrokes echoed locally')
                os.write(terminal, display)
                self.assertEqual(receive(master, len(display)), display)
            self.assertEqual(termios.tcgetattr(terminal), before)

    def test_miniterm_escape_stops_blocked_helper_and_restores_terminal(self):
        self.check_escape_stops_blocked_helper(['open', '--miniterm', '--escape'],
                                              ['10997', 'open', '', '0', '115200', 'false', 'miniterm'])

    def test_ble_escape_stops_blocked_helper_and_restores_terminal(self):
        self.check_escape_stops_blocked_helper(['ble', '--device', '02:A1:B2:C3:D4:E5', '--miniterm', '--escape'],
                                              ['10997', 'ble', '02:A1:B2:C3:D4:E5', 'miniterm'])

    def check_escape_stops_blocked_helper(self, args, payload):
        if sys.platform == 'win32':
            return
        import errno
        import pty
        import select
        import signal
        import termios

        with tempfile.TemporaryDirectory() as isolated:
            root = Path(isolated)
            jar = root / 'usb-serial-binder.jar'
            jar.touch(mode=0o400)
            helper = root / 'app_process'
            helper.write_text(f'#!{sys.executable}\n' + f'''import os, signal, sys
assert sys.argv[4:] == {payload!r}
signal.signal(signal.SIGINT, signal.SIG_DFL)
os.write(1, b'\\x1b[2Kready\\r\\n')
signal.pause()
''', encoding='utf-8')
            helper.chmod(0o700)
            child, fd = pty.fork()
            if child == 0:
                before = termios.tcgetattr(0)
                try:
                    with patch.object(cli, 'installed_uid', return_value=10997), \
                         patch.object(cli, 'ROOT', root), patch.object(cli, 'APP_PROCESS', str(helper)):
                        code = cli.main(args)
                except BaseException:
                    os._exit(2)
                os._exit(0 if code == 0 and termios.tcgetattr(0) == before else 1)
            try:
                display = b'\x1b[2Kready\r\n'
                received = b''
                while len(received) < len(display):
                    self.assertTrue(select.select([fd], [], [], 3)[0], 'PTY helper did not start')
                    chunk = os.read(fd, len(display) - len(received))
                    self.assertTrue(chunk, 'PTY helper exited prematurely')
                    received += chunk
                self.assertEqual(received, display)
                os.write(fd, b'\x1d')
                self.assertTrue(select.select([fd], [], [], 3)[0], 'Ctrl+] did not interrupt blocked helper')
                try:
                    remaining = os.read(fd, 64)
                except OSError as failure:
                    if failure.errno != errno.EIO:  # Linux PTY EOF
                        raise
                    remaining = b''
                self.assertEqual(remaining, b'', 'local exit printed or echoed bytes')
                _, status = os.waitpid(child, 0)
                child = None
                self.assertEqual(os.waitstatus_to_exitcode(status), 0)
            finally:
                if child is not None:
                    try:
                        os.killpg(child, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    os.waitpid(child, 0)
                os.close(fd)


if __name__ == '__main__':
    unittest.main()
