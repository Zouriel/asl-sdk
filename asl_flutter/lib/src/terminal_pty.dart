import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_pty/flutter_pty.dart';

import '../asl_flutter.dart';

/// The terminal-process operations required by the UI.
abstract class TerminalPty {
  Stream<Uint8List> get output;
  Future<int> get exitCode;
  void write(Uint8List data);
  void resize(int rows, int columns);
  bool kill();
}

/// Factory signature used to create a configured terminal process.
typedef TerminalPtyFactory = TerminalPty Function({
  required String home,
  required int rows,
  required int columns,
  required TerminalPtySpec spec,
});

/// Process specification for a terminal pseudoterminal.
class TerminalPtySpec {
  const TerminalPtySpec({
    required this.executable,
    required this.arguments,
    required this.environment,
    required this.workingDirectory,
  });
  final String executable;
  final List<String> arguments;
  final Map<String, String> environment;
  final String workingDirectory;
}

/// Returns the Android shell specification used before the rootfs is ready.
TerminalPtySpec androidShellSpec(String home) => TerminalPtySpec(
  executable: '/system/bin/sh',
  arguments: const ['-l'],
  workingDirectory: home,
  environment: {
    'TERM': 'xterm-256color',
    'HOME': home,
    'PATH': '$home/bin:/system/bin:/system/xbin',
    'TMPDIR': '$home/tmp',
    'SHELL': '/system/bin/sh',
  },
);

/// Converts an ASL rootfs command into a terminal process specification.
TerminalPtySpec specFromAslCommand(AslCommand command) => TerminalPtySpec(
  executable: command.executable,
  arguments: command.arguments,
  environment: command.environment,
  workingDirectory: command.workingDirectory,
);

/// [TerminalPty] backed by the native `flutter_pty` implementation.
class NativeTerminalPty implements TerminalPty {
  NativeTerminalPty({
    required String home,
    required int rows,
    required int columns,
    required TerminalPtySpec spec,
  }) : _pty = Pty.start(
         spec.executable,
         arguments: spec.arguments,
         workingDirectory: spec.workingDirectory,
         rows: rows,
         columns: columns,
         environment: spec.environment,
       );
  final Pty _pty;
  @override
  Stream<Uint8List> get output => _pty.output;
  @override
  Future<int> get exitCode => _pty.exitCode;
  @override
  void write(Uint8List data) => _pty.write(data);
  @override
  void resize(int rows, int columns) => _pty.resize(rows, columns);
  bool _exited = false;
  @override
  bool kill() {
    unawaited(_pty.exitCode.then((_) => _exited = true));
    final sent = _pty.kill(ProcessSignal.sighup);
    Timer(const Duration(milliseconds: 800), () {
      if (!_exited) _pty.kill(ProcessSignal.sigkill);
    });
    return sent;
  }
}

/// Creates a [NativeTerminalPty] using [TerminalPtyFactory]'s signature.
TerminalPty nativeTerminalPtyFactory({
  required String home,
  required int rows,
  required int columns,
  required TerminalPtySpec spec,
}) => NativeTerminalPty(home: home, rows: rows, columns: columns, spec: spec);

/// UTF-8 encodes terminal input text.
Uint8List terminalBytes(String value) => Uint8List.fromList(utf8.encode(value));
