"""Version flexibility, offline provisioning and rollback tests; no downloads or Android."""
import contextlib
import importlib.util
import io
import json
import lzma
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

TOOLS = Path(__file__).resolve().parent.parent / 'src/main/resources/runtime/tool-setup'
sys.path.insert(0, str(TOOLS))


def load(name):
    spec = importlib.util.spec_from_file_location(name, TOOLS / (name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class ToolSetupTest(unittest.TestCase):
    def pip_result(self, args):
        if '--dest' in args:
            folder = Path(args[args.index('--dest') + 1])
            folder.mkdir(parents=True, exist_ok=True)
            self.wheel(folder, 'fixture')
        if '--target' in args:
            Path(args[args.index('--target') + 1]).mkdir()
        return subprocess.CompletedProcess(args, 0, stdout='', stderr='')

    def wheel(self, folder, name, requires=(), tag='py3-none-any'):
        folder.mkdir(parents=True, exist_ok=True)
        path = folder / f'{name}-1.0-{tag}.whl'
        info = f'{name}-1.0.dist-info'
        with zipfile.ZipFile(path, 'w') as archive:
            metadata = f'Metadata-Version: 2.1\nName: {name}\nVersion: 1.0\n'
            metadata += ''.join(f'Requires-Dist: {dependency}\n' for dependency in requires)
            archive.writestr(info + '/METADATA', metadata)
            archive.writestr(info + '/WHEEL', f'Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: {tag}\n')
            archive.writestr(info + '/RECORD', '')
        return path

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='ddhc-setup-test-')
        self.root = Path(self.temp.name)
        self.setup = load('setup_tools')

    def tearDown(self):
        self.temp.cleanup()

    def test_versions_cannot_inject_pip_options_or_paths(self):
        support = load('tool_support')
        for value in ('17.2.0', '3.14.10', '18.0.0rc1'):
            self.assertEqual(support.version(value), value)
        for value in ('--upgrade', '../escape', '1.2;echo', '1.0 --index-url x'):
            with self.assertRaises(ValueError):
                support.version(value)

    def test_target_frida_downloads_use_pinned_metadata_without_github_api(self):
        support = load('tool_support')
        target = support.POLICY['frida']
        fetch = unittest.mock.Mock(side_effect=AssertionError('unexpected metadata request'))
        assets = support.frida_release_assets(target, fetch)
        expected = {f'frida-{kind}-{target}-android-{arch}{suffix}.xz'
                    for kind, suffix in (('server', ''), ('gadget', '.so'))
                    for arch in ('arm', 'arm64', 'x86', 'x86_64')}
        self.assertEqual(set(assets), expected)
        for name, asset in assets.items():
            self.assertRegex(asset['digest'], r'^sha256:[0-9a-f]{64}$')
            self.assertGreater(asset['size'], 0)
            self.assertEqual(asset['browser_download_url'], f'https://github.com/frida/frida/releases/download/{target}/{name}')
        fetch.assert_not_called()

    def test_non_target_frida_downloads_read_official_metadata(self):
        support = load('tool_support')
        entry = {'name': 'frida-fixture'}
        response = io.StringIO(json.dumps({'tag_name': '16.5.9', 'assets': [entry]}))
        fetch = unittest.mock.Mock(return_value=response)
        self.assertEqual(support.frida_release_assets('16.5.9', fetch), {'frida-fixture': entry})
        fetch.assert_called_once_with('https://api.github.com/repos/frida/frida/releases/tags/16.5.9')

    def test_non_target_python_does_not_block_adb_or_frida_preparation(self):
        fake = unittest.mock.Mock()
        with patch.object(self.setup, 'load', return_value=fake), patch.object(self.setup.sys, 'version_info', (3, 12)), contextlib.redirect_stdout(io.StringIO()):
            self.setup.prepare(self.root, 'download', 'server', offline=True, versions={'frida': '16.5.9'})
        self.assertEqual(fake.prepare.call_args.kwargs['version'], '16.5.9')
        self.assertTrue(fake.prepare.call_args.kwargs['unpack_only'])

    def test_offline_custom_frida_set_uses_selected_version_and_checks_abi(self):
        module = load('prepare_frida')
        version = '16.5.9'
        archives = self.root / 'archives'
        archives.mkdir()
        for arch, (machine, elf_class) in module.ARCHITECTURES.items():
            header = bytearray(20)
            header[:4] = b'\x7fELF'
            header[4:6] = bytes([elf_class, 1])
            header[18:20] = machine.to_bytes(2, 'little')
            (archives / (module.filename(arch, version) + '.xz')).write_bytes(lzma.compress(header))
        with patch.object(module, 'request', side_effect=AssertionError('network')), contextlib.redirect_stdout(io.StringIO()):
            module.prepare(self.root / 'servers', archives, unpack_only=True, version=version)
        manifest = json.loads((self.root / 'servers/manifest.json').read_text())
        self.assertEqual(manifest['version'], version)
        self.assertEqual(len(manifest['servers']), 4)
        self.assertTrue(all(version in e['file'] and not e['verified_against_github'] for e in manifest['servers']))

    def test_custom_proxy_uses_resolver_and_offline_wheelhouse(self):
        calls = []
        def run(args, **kwargs):
            calls.append(args)
            return self.pip_result(args)
        versions = dict(self.setup.POLICY, mitmproxy='11.0.2', mitmproxyRs='0.11.5')
        wheels = self.root / 'cache/wheelhouse/proxy'
        wheels.mkdir(parents=True)
        self.wheel(wheels, 'fixture')
        with patch.object(self.setup.subprocess, 'run', side_effect=run), patch.object(self.setup.sys, 'version_info', (3, 12)), contextlib.redirect_stdout(io.StringIO()):
            self.setup.install_packages(self.root, 'proxy', versions, True, self.root / 'cache')
        install = next(args for args in calls if '--target' in args)
        self.assertIn('mitmproxy==11.0.2', install)
        self.assertNotIn('-r', install)
        self.assertTrue(all('--no-index' in args for args in calls if 'pip' in args))
        self.assertEqual(install[install.index('--timeout') + 1], '60')
        self.assertEqual(install[install.index('--retries') + 1], '5')
        self.assertIn(str(wheels), install)
        self.assertTrue((self.root / 'proxy-python').is_dir())

    def test_failed_package_validation_keeps_previous_installation(self):
        previous = self.root / 'frida-python/working'
        previous.parent.mkdir()
        previous.write_text('keep')
        def run(args, **kwargs):
            if 'pip' not in args:
                raise RuntimeError('import failed')
            return self.pip_result(args)
        with patch.object(self.setup.subprocess, 'run', side_effect=run), contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaisesRegex(RuntimeError, 'import failed'):
                self.setup.install_packages(self.root, 'capture', self.setup.POLICY, False, self.root / 'cache')
        self.assertEqual(previous.read_text(), 'keep')
        self.assertFalse(any(p.name.startswith('.ddhc-pip-') for p in self.root.iterdir()))

    def test_intel_mac_proxy_can_mix_local_wheels_and_pypi(self):
        cache = self.root / 'cache'
        wheelhouse = cache / 'wheelhouse/proxy'
        wheelhouse.mkdir(parents=True)

        def run(args, **kwargs):
            return self.pip_result(args)

        with patch.object(self.setup, 'host_key', return_value=('macos', 'x64')), \
                patch.object(self.setup.subprocess, 'run', side_effect=run) as execute, \
                patch.object(self.setup.sys, 'version_info', (3, 14)), contextlib.redirect_stdout(io.StringIO()):
            self.setup.install_packages(self.root, 'proxy', self.setup.POLICY, False, cache)

        download = next(call.args[0] for call in execute.call_args_list if 'download' in call.args[0])
        install = next(call.args[0] for call in execute.call_args_list if '--target' in call.args[0])
        self.assertEqual(download[download.index('--find-links') + 1], str(wheelhouse))
        self.assertNotIn('--no-index', download)
        self.assertIn('--no-index', install)
        self.assertIn('--only-binary=:all:', download)
        self.assertTrue((wheelhouse / 'wheelhouse.json').is_file())

    def test_empty_offline_bundle_fails_before_pip_and_keeps_working_packages(self):
        previous = self.root / 'proxy-python/working'
        previous.parent.mkdir()
        previous.write_text('keep')
        with patch.object(self.setup.subprocess, 'run', side_effect=AssertionError('must not run pip')):
            with self.assertRaisesRegex(self.setup.OfflinePackagesError, 'no wheel files'):
                self.setup.install_packages(self.root, 'proxy', self.setup.POLICY, True, self.root / 'cache')
        self.assertEqual(previous.read_text(), 'keep')
        self.assertFalse(any(path.name.startswith('.ddhc-pip-') for path in self.root.iterdir()))

    def test_real_offline_resolver_checks_transitive_dependencies_without_installing(self):
        folder = self.root / 'wheels with spaces'
        self.wheel(folder, 'ddh_offline_fixture', requires=['ddh_offline_dependency==1.0'])
        with self.assertRaises(self.setup.OfflinePackagesError) as failure:
            self.setup.check_wheelhouse('capture', folder, ['ddh_offline_fixture==1.0'])
        self.assertIn('ddh_offline_dependency', failure.exception.requirement)
        self.wheel(folder, 'ddh_offline_dependency')
        self.setup.check_wheelhouse('capture', folder, ['ddh_offline_fixture==1.0'])

    def test_real_offline_resolver_rejects_foreign_platform_wheels(self):
        folder = self.root / 'wheels'
        tag = 'cp314-cp314-manylinux_2_17_x86_64' if sys.platform == 'win32' else 'cp314-cp314-win_amd64'
        self.wheel(folder, 'ddh_foreign_fixture', tag=tag)
        with self.assertRaises(self.setup.OfflinePackagesError):
            self.setup.check_wheelhouse('proxy', folder, ['ddh_foreign_fixture==1.0'])

    def test_offline_metadata_cannot_trigger_direct_network_downloads(self):
        folder = self.root / 'wheels'
        self.wheel(folder, 'ddh_fixture', requires=['remote @ https://example.invalid/remote.whl'])
        with patch.object(self.setup.subprocess, 'run', side_effect=AssertionError('must not invoke pip')):
            with self.assertRaisesRegex(self.setup.OfflinePackagesError, 'direct dependency URLs'):
                self.setup.check_wheelhouse('proxy', folder, ['ddh_fixture==1.0'])

    def test_cli_returns_structured_offline_error_without_failed_command_dump(self):
        output, errors = io.StringIO(), io.StringIO()
        argv = ['setup_tools.py', '--root', str(self.root), '--action', 'download', '--component', 'proxy', '--offline']
        with patch.object(sys, 'argv', argv), contextlib.redirect_stdout(output), contextlib.redirect_stderr(errors):
            self.assertEqual(self.setup.main(), 1)
        event = next(line for line in output.getvalue().splitlines() if line.startswith('DDHC_SETUP_ERROR:'))
        self.assertEqual(json.loads(event.split(':', 1)[1])['kind'], 'offline-packages')
        self.assertNotIn('returned non-zero exit status', errors.getvalue())

    def test_local_wireguard_version_is_selectable_offline(self):
        module = load('prepare_extra_tools')
        source = self.root / 'local.apk'
        with zipfile.ZipFile(source, 'w') as archive:
            archive.writestr('AndroidManifest.xml', b'manifest')
            archive.writestr('classes.dex', b'dex')
        with patch.object(module, 'get', side_effect=AssertionError('network')), contextlib.redirect_stdout(io.StringIO()):
            module.prepare_wireguard(self.root, apk=source, offline=True, version='1.0.20250531')
        self.assertTrue((self.root / 'android-tools/com.wireguard.android-1.0.20250531.apk').is_file())

    def test_download_progress_has_known_and_unknown_size(self):
        module = load('tool_support')
        for length in (300000, None):
            source = io.BytesIO(b'x' * 300000)
            source.headers = {'Content-Length': str(length)} if length else {}
            log = io.StringIO()
            output = io.BytesIO()
            with contextlib.redirect_stdout(log):
                module.copy_download(source, output, 'fixture')
            events = [json.loads(line.split(':', 1)[1]) for line in log.getvalue().splitlines()]
            self.assertEqual(events[-1]['bytes'], 300000)
            self.assertEqual(events[-1]['total'], length or -1)
            self.assertEqual(len(output.getvalue()), 300000)

    def test_truncated_or_oversized_download_fails(self):
        module = load('tool_support')
        source = io.BytesIO(b'x')
        source.headers = {'Content-Length': '100'}
        with contextlib.redirect_stdout(io.StringIO()), self.assertRaisesRegex(ValueError, 'Incomplete'):
            module.copy_download(source, io.BytesIO(), 'fixture')
        with self.assertRaisesRegex(ValueError, 'size limit'):
            module.copy_download(source, io.BytesIO(), 'fixture', limit=5)


if __name__ == '__main__':
    unittest.main()
