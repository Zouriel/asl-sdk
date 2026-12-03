import 'dart:async';

import 'package:flutter/services.dart';

export 'src/terminal_pty.dart';

/// A resolved host-process invocation for a command inside the ASL rootfs.
class AslCommand {
  const AslCommand({
    required this.executable,
    required this.arguments,
    required this.environment,
    required this.workingDirectory,
  });
  final String executable;
  final List<String> arguments;
  final Map<String, String> environment;
  final String workingDirectory;

  /// Decodes the Android method-channel representation.
  factory AslCommand.fromMap(Map<Object?, Object?> map) => AslCommand(
    executable: map['executable']! as String,
    arguments: [for (final x in map['arguments']! as List) x as String],
    environment: {
      for (final e in (map['environment']! as Map).entries)
        e.key as String: e.value as String,
    },
    workingDirectory: map['workingDirectory']! as String,
  );
}

/// Base type for rootfs installation progress emitted by [AslRuntime].
sealed class AslInstallProgress {
  const AslInstallProgress();
}

/// Download progress; [percent] is null until Android knows the content size.
class AslDownloadProgress extends AslInstallProgress {
  const AslDownloadProgress(this.percent);
  final int? percent;
}

/// Archive extraction progress; [percent] is null until it is available.
class AslExtractProgress extends AslInstallProgress {
  const AslExtractProgress(this.percent);
  final int? percent;
}

/// Signals preparation of the freshly installed rootfs.
class AslPreparing extends AslInstallProgress {
  const AslPreparing();
}

/// Signals that installation and preparation completed.
class AslInstalled extends AslInstallProgress {
  const AslInstalled();
}

/// Signals an installation failure with its user-facing [message].
class AslInstallFailed extends AslInstallProgress {
  const AslInstallFailed(this.message);
  final String message;
}

/// Flutter API for an ASL runtime configured by the Android host.
abstract class AslRuntime {
  factory AslRuntime() = MethodChannelAslRuntime;

  /// Host configuration is registered natively; Dart cannot pass Android resources, intents or lambdas.
  Future<void> configure();
  Future<bool> isInstalled();
  Future<void> install({required Uri url, required String sha256});
  Stream<AslInstallProgress> get installProgress;
  Future<AslCommand> shellCommand({String? cwd});
  Future<AslCommand?> execCommand(List<String> argv, {String? cwd});
  Future<String?> prepare();
  Future<void> setActiveSessions(int count);
}

/// Method-channel implementation of [AslRuntime].
class MethodChannelAslRuntime implements AslRuntime {
  static const _methods = MethodChannel('com.zouriel.asl/runtime');
  static const _events = EventChannel('com.zouriel.asl/runtime/events');
  @override
  Future<void> configure() => _methods.invokeMethod<void>('configure');
  @override
  Future<bool> isInstalled() async =>
      await _methods.invokeMethod<bool>('isInstalled') ?? false;
  @override
  Future<void> install({required Uri url, required String sha256}) => _methods
      .invokeMethod<void>('install', {'url': url.toString(), 'sha256': sha256});
  @override
  Stream<AslInstallProgress> get installProgress => _events
      .receiveBroadcastStream()
      .where((raw) => raw is Map)
      .cast<Map>()
      .map((raw) {
        final m = raw.cast<Object?, Object?>();
        final p = (m['percent'] as num?)?.toInt();
        return switch (m['kind']) {
          'download' => AslDownloadProgress(p),
          'extract' => AslExtractProgress(p),
          'preparing' => const AslPreparing(),
          'installed' => const AslInstalled(),
          'failed' => AslInstallFailed('${m['message'] ?? ''}'),
          _ => AslInstallFailed('unknown install event'),
        };
      });
  @override
  Future<AslCommand> shellCommand({String? cwd}) async => AslCommand.fromMap(
    (await _methods.invokeMapMethod<Object?, Object?>('shellCommand', {
      'cwd': cwd,
    }))!,
  );
  @override
  Future<AslCommand?> execCommand(List<String> argv, {String? cwd}) async {
    final map = await _methods.invokeMapMethod<Object?, Object?>(
      'execCommand',
      {'argv': argv, 'cwd': cwd},
    );
    return map == null ? null : AslCommand.fromMap(map);
  }

  @override
  Future<String?> prepare() => _methods.invokeMethod<String>('prepare');
  @override
  Future<void> setActiveSessions(int count) =>
      _methods.invokeMethod<void>('setActiveSessions', {'count': count});
}
