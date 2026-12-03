import 'package:asl_flutter/asl_flutter.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('Arch Linux starts exactly as the runtime describes', () {
    const command = AslCommand(
      executable: '/data/app/x/lib/arm64/libproot.so',
      arguments: [
        '--rootfs=/data/data/x/files/arch',
        '/usr/local/libexec/login',
      ],
      environment: {'PROOT_LOADER': '/data/app/x/lib/arm64/libproot-loader.so'},
      workingDirectory: '/data/data/x/files/arch',
    );
    final spec = specFromAslCommand(command);
    expect(spec.executable, command.executable);
    expect(spec.arguments, command.arguments);
    expect(spec.environment, command.environment);
    expect(spec.workingDirectory, command.workingDirectory);
  });

  test('without Arch: Android\'s own sh', () {
    final spec = androidShellSpec('/data/data/example/files');
    expect(spec.executable, '/system/bin/sh');
    expect(spec.arguments, const ['-l']);
    expect(
      spec.environment['PATH'],
      '/data/data/example/files/bin:/system/bin:/system/xbin',
    );
    expect(spec.environment, isNot(contains('ENV')));
  });
}
