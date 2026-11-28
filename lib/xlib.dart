// xlib.dart
import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:usb_serial/usb_serial.dart';

Color _xAlpha(Color c, double opacity) =>
    c.withOpacity(opacity.clamp(0.0, 1.0));

class DocSection {
  final String title;
  final String content;
  const DocSection({required this.title, required this.content});
}

Future<void> showAppDialog(
  BuildContext context,
  String title,
  String message, {
  bool isError = false,
}) async {
  if (!context.mounted) return;
  await showDialog<void>(
    context: context,
    builder: (ctx) => AlertDialog(
      backgroundColor: const Color(0xFF1C1C1E),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      title: Row(
        children: [
          Icon(
            isError ? Icons.error_outline : Icons.info_outline,
            color: isError ? Colors.redAccent : Colors.amberAccent,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              title,
              style: TextStyle(
                color: isError ? Colors.redAccent : Colors.amberAccent,
                fontSize: 18,
                fontWeight: FontWeight.bold,
              ),
            ),
          ),
        ],
      ),
      content: Text(
        message,
        style:
            const TextStyle(color: Colors.white70, fontSize: 15, height: 1.4),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(ctx),
          child: const Text(
            "OK",
            style:
                TextStyle(color: Colors.blueAccent, fontWeight: FontWeight.bold),
          ),
        ),
      ],
    ),
  );
}

// ==========================================
// СЕРВИС USB SERIAL И ТЕЛЕМЕТРИИ
// ==========================================
class SerialService {
  SerialService._();

  static UsbPort? usbPort;
  static UsbDevice? activeDevice;
  static bool isConnected = false;
  static bool isBusy = false;
  static String lastResponse = "";
  static String terminalLog = "";

  static double gyroRoll = 0.0;
  static double gyroPitch = 0.0;
  static double gyroYaw = 0.0;
  static double accelX = 0.0;
  static double accelY = 0.0;
  static double accelZ = 1.0;

  static final StreamController<String> logController =
      StreamController<String>.broadcast();
  static final StreamController<void> telemetryController =
      StreamController<void>.broadcast();

  static StreamSubscription<String>? _readSub;
  static final StringBuffer _lineBuf = StringBuffer();

  static void appendLog(String text) {
    terminalLog = "$terminalLog$text";
    if (terminalLog.length > 40000) {
      terminalLog = terminalLog.substring(terminalLog.length - 40000);
    }
    if (!logController.isClosed) {
      logController.add(terminalLog);
    }
  }

  static void clearLog() {
    terminalLog = "";
    if (!logController.isClosed) {
      logController.add(terminalLog);
    }
  }

  static Future<bool> connectDevice(
    UsbDevice device, {
    int baudRate = 115200,
    bool autoDisconnectIfSame = true,
  }) async {
    if (isBusy) return false;
    if (autoDisconnectIfSame &&
        isConnected &&
        activeDevice?.deviceId == device.deviceId) {
      return true;
    }

    isBusy = true;
    try {
      await _closeInternal();
      final port = await device.create();
      if (port == null) {
        lastResponse = "Не удалось создать UsbPort";
        appendLog(">> ERROR: create() returned null\n");
        return false;
      }

      final opened = await port.open();
      if (!opened) {
        lastResponse = "Не удалось открыть порт (port.open() == false)";
        appendLog(">> ERROR: port.open() returned false\n");
        return false;
      }

      await port.setDTR(true);
      await port.setRTS(true);
      await port.setPortParameters(
        baudRate,
        UsbPort.DATABITS_8,
        UsbPort.STOPBITS_1,
        UsbPort.PARITY_NONE,
      );

      usbPort = port;
      activeDevice = device;
      isConnected = true;
      lastResponse = "Connected @ $baudRate";
      appendLog(
          ">> CONNECTED: ${device.productName ?? device.deviceName} ($baudRate)\n");

      final Stream<Uint8List>? rawStream = port.inputStream;
      if (rawStream != null) {
        _readSub = rawStream
            .transform<String>(
              StreamTransformer<Uint8List, String>.fromHandlers(
                handleData: (Uint8List data, EventSink<String> sink) {
                  sink.add(utf8.decode(data, allowMalformed: true));
                },
              ),
            )
            .listen(
          _onIncomingChunk,
          onError: (Object err) {
            appendLog(">> SERIAL READ ERROR: $err\n");
          },
          onDone: () {
            unawaited(disconnect());
          },
        );
      }

      return true;
    } catch (e) {
      lastResponse = e.toString();
      appendLog(">> CONNECT EXCEPTION: $e\n");
      await _closeInternal();
      return false;
    } finally {
      isBusy = false;
    }
  }

  static void _onIncomingChunk(String chunk) {
    appendLog(chunk);
    _lineBuf.write(chunk);
    final raw = _lineBuf.toString();
    final lines = raw.split('\n');
    _lineBuf.clear();
    if (!raw.endsWith('\n')) {
      _lineBuf.write(lines.removeLast());
    }
    for (final l in lines) {
      _parseTelemetryLine(l.trim());
    }
  }

  static void _parseTelemetryLine(String line) {
    if (line.isEmpty) return;
    final parts = line.split(RegExp(r'\s+'));
    bool updated = false;
    for (final p in parts) {
      if (p.startsWith('r:')) {
        gyroRoll = double.tryParse(p.substring(2)) ?? gyroRoll;
        updated = true;
      } else if (p.startsWith('p:')) {
        gyroPitch = double.tryParse(p.substring(2)) ?? gyroPitch;
        updated = true;
      } else if (p.startsWith('y:')) {
        gyroYaw = double.tryParse(p.substring(2)) ?? gyroYaw;
        updated = true;
      } else if (p.startsWith('ax:')) {
        accelX = double.tryParse(p.substring(3)) ?? accelX;
        updated = true;
      } else if (p.startsWith('ay:')) {
        accelY = double.tryParse(p.substring(3)) ?? accelY;
        updated = true;
      } else if (p.startsWith('az:')) {
        accelZ = double.tryParse(p.substring(3)) ?? accelZ;
        updated = true;
      }
    }
    if (updated && !telemetryController.isClosed) {
      telemetryController.add(null);
    }
  }

  static Future<void> sendCommand(String cmd) async {
    final trimmed = cmd.trim();
    if (trimmed.isEmpty) return;
    appendLog("> $trimmed\n");
    final port = usbPort;
    if (!isConnected || port == null) {
      appendLog(">> WARN: Serial не подключён\n");
      return;
    }
    try {
      await port.write(Uint8List.fromList(utf8.encode("$trimmed\r\n")));
    } catch (e) {
      lastResponse = e.toString();
      appendLog(">> WRITE ERROR: $e\n");
    }
  }

  static Future<void> _closeInternal() async {
    try {
      await _readSub?.cancel();
    } catch (_) {}
    _readSub = null;
    try {
      await usbPort?.close();
    } catch (_) {}
    usbPort = null;
    activeDevice = null;
    isConnected = false;
  }

  static Future<void> disconnect() async {
    if (isBusy) return;
    isBusy = true;
    try {
      await _closeInternal();
      lastResponse = "Disconnected";
      appendLog(">> DISCONNECTED\n");
    } finally {
      isBusy = false;
    }
  }
}

// ==========================================
// СЕРВИС DFU (КАНАЛ xfire/usb_dfu)
// ==========================================
class DfuService {
  DfuService._();

  static const MethodChannel _dfuChannel = MethodChannel('xfire/usb_dfu');

  static Future<void> flashF401({
    required String assetPath,
    required int startAddress,
    required void Function(String status, double progress) onProgress,
  }) async {
    onProgress("Загрузка образа $assetPath...", 0.08);
    final ByteData data = await rootBundle.load(assetPath);
    final Uint8List bytes = data.buffer.asUint8List(
      data.offsetInBytes,
      data.lengthInBytes,
    );

    _dfuChannel.setMethodCallHandler((call) async {
      if (call.method == 'onProgress') {
        final args =
            Map<String, dynamic>.from(call.arguments as Map? ?? const {});
        final msg = (args['message'] ?? '').toString();
        final pct =
            ((args['progress'] as num?)?.toDouble() ?? 0.0).clamp(0.0, 1.0);
        onProgress(msg, pct);
      }
      return null;
    });

    try {
      await _dfuChannel.invokeMethod<bool>('flashFirmware', {
        'firmware': bytes,
        'startAddress': startAddress,
      });
      onProgress("Прошивка успешно завершена", 1.0);
    } finally {
      _dfuChannel.setMethodCallHandler(null);
    }
  }
}

// ==========================================
// БАЗОВЫЕ UI-КОМПОНЕНТЫ XFIRE (FLUTTER 3.22.3)
// ==========================================
class XFireExpansionCard extends StatelessWidget {
  final String title;
  final String subtitle;
  final IconData icon;
  final List<Widget> children;

  const XFireExpansionCard({
    super.key,
    required this.title,
    required this.subtitle,
    required this.icon,
    required this.children,
  });

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 6.0),
      color: const Color(0xFF141416),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: const BorderSide(color: Colors.white12),
      ),
      child: ExpansionTile(
        leading: Icon(icon, color: Colors.amberAccent),
        title: Text(
          title,
          style: const TextStyle(
            fontSize: 17,
            fontWeight: FontWeight.bold,
            color: Colors.white,
          ),
        ),
        subtitle: Text(
          subtitle,
          style:
              const TextStyle(fontSize: 13, color: Colors.white60, height: 1.3),
        ),
        iconColor: Colors.amberAccent,
        collapsedIconColor: Colors.white54,
        children: [
          ...children,
          const SizedBox(height: 8),
        ],
      ),
    );
  }
}

Widget _cmdBadge(String commandName) {
  return Container(
    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
    decoration: BoxDecoration(
      color: _xAlpha(Colors.blueAccent, 0.18),
      borderRadius: BorderRadius.circular(8),
    ),
    child: Text(
      commandName,
      style: const TextStyle(
        fontFamily: 'monospace',
        fontSize: 12,
        color: Colors.blueAccent,
        fontWeight: FontWeight.bold,
      ),
    ),
  );
}

class XFireSliderCard extends StatelessWidget {
  final String title;
  final String commandName;
  final double value;
  final double min;
  final double max;
  final int divisions;
  final String unit;
  final ValueChanged<double> onChanged;
  final ValueChanged<double> onChangeEnd;

  const XFireSliderCard({
    super.key,
    required this.title,
    required this.commandName,
    required this.value,
    required this.min,
    required this.max,
    required this.divisions,
    required this.unit,
    required this.onChanged,
    required this.onChangeEnd,
  });

  @override
  Widget build(BuildContext context) {
    final safeMin = min.isFinite ? min : 0.0;
    final safeMax = (max.isFinite && max > safeMin) ? max : safeMin + 1.0;
    final safeVal = value.isFinite ? value.clamp(safeMin, safeMax) : safeMin;
    final formatted = safeVal % 1 == 0
        ? safeVal.toStringAsFixed(0)
        : safeVal.toStringAsFixed(2);

    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 5.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white10),
      ),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(14, 12, 14, 8),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Text(
                    title,
                    style: const TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.w600,
                      color: Colors.white,
                      height: 1.25,
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                _cmdBadge(commandName),
              ],
            ),
            const SizedBox(height: 6),
            Text(
              unit.isEmpty ? formatted : "$formatted $unit",
              style: const TextStyle(
                fontFamily: 'monospace',
                fontSize: 15,
                fontWeight: FontWeight.bold,
                color: Colors.amberAccent,
              ),
            ),
            Slider(
              value: safeVal,
              min: safeMin,
              max: safeMax,
              divisions: divisions.clamp(1, 2000),
              activeColor: Colors.blueAccent,
              inactiveColor: Colors.white24,
              onChanged: onChanged,
              onChangeEnd: onChangeEnd,
            ),
          ],
        ),
      ),
    );
  }
}

class XFireSwitchCard extends StatelessWidget {
  final String title;
  final String commandName;
  final bool value;
  final ValueChanged<bool> onChanged;

  const XFireSwitchCard({
    super.key,
    required this.title,
    required this.commandName,
    required this.value,
    required this.onChanged,
  });

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 5.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white10),
      ),
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
        child: Row(
          children: [
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    title,
                    style: const TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.w600,
                      color: Colors.white,
                      height: 1.25,
                    ),
                  ),
                  const SizedBox(height: 4),
                  _cmdBadge(commandName),
                ],
              ),
            ),
            Switch(
              value: value,
              activeColor: Colors.blueAccent,
              onChanged: onChanged,
            ),
          ],
        ),
      ),
    );
  }
}

class XFireSegmentedCard extends StatelessWidget {
  final String title;
  final String commandName;
  final List<String> options;
  final int selectedIndex;
  final ValueChanged<int> onSelected;

  const XFireSegmentedCard({
    super.key,
    required this.title,
    required this.commandName,
    required this.options,
    required this.selectedIndex,
    required this.onSelected,
  });

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 5.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white10),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Text(
                    title,
                    style: const TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.w600,
                      color: Colors.white,
                      height: 1.25,
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                _cmdBadge(commandName),
              ],
            ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: List.generate(options.length, (idx) {
                final active = idx == selectedIndex;
                return ChoiceChip(
                  label: Text(
                    options[idx],
                    style: TextStyle(
                      color: active ? Colors.black : Colors.white70,
                      fontWeight: FontWeight.bold,
                      fontSize: 13,
                    ),
                  ),
                  selected: active,
                  selectedColor: Colors.amberAccent,
                  backgroundColor: const Color(0xFF242428),
                  onSelected: (_) => onSelected(idx),
                );
              }),
            ),
          ],
        ),
      ),
    );
  }
}

class XFireActionCard extends StatelessWidget {
  final String title;
  final String commandName;
  final VoidCallback onTap;

  const XFireActionCard({
    super.key,
    required this.title,
    required this.commandName,
    required this.onTap,
  });

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 5.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white10),
      ),
      child: ListTile(
        onTap: onTap,
        title: Text(
          title,
          style: const TextStyle(
            fontSize: 15,
            fontWeight: FontWeight.w600,
            color: Colors.white,
          ),
        ),
        subtitle: Padding(
          padding: const EdgeInsets.only(top: 4),
          child: Align(
            alignment: Alignment.centerLeft,
            child: _cmdBadge(commandName),
          ),
        ),
        trailing:
            const Icon(Icons.play_arrow_rounded, color: Colors.amberAccent),
      ),
    );
  }
}

class XFireResetCard extends StatelessWidget {
  final String hint;
  final VoidCallback onReset;

  const XFireResetCard({
    super.key,
    required this.hint,
    required this.onReset,
  });

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 6.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: BorderSide(color: _xAlpha(Colors.orangeAccent, 0.35)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Row(
          children: [
            Expanded(
              child: Text(
                hint,
                style: const TextStyle(
                    fontSize: 13, color: Colors.white70, height: 1.3),
              ),
            ),
            const SizedBox(width: 10),
            OutlinedButton.icon(
              onPressed: onReset,
              icon: const Icon(Icons.restore,
                  size: 18, color: Colors.orangeAccent),
              label: const Text(
                "Сброс",
                style: TextStyle(
                    color: Colors.orangeAccent, fontWeight: FontWeight.bold),
              ),
              style: OutlinedButton.styleFrom(
                side: BorderSide(color: _xAlpha(Colors.orangeAccent, 0.5)),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class XFireBatchApplyCard extends StatelessWidget {
  final String hint;
  final List<String> parameters;

  const XFireBatchApplyCard({
    super.key,
    required this.hint,
    required this.parameters,
  });

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 6.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: BorderSide(color: _xAlpha(Colors.blueAccent, 0.35)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Row(
          children: [
            Expanded(
              child: Text(
                hint,
                style: const TextStyle(
                    fontSize: 13, color: Colors.white70, height: 1.3),
              ),
            ),
            const SizedBox(width: 10),
            ElevatedButton.icon(
              onPressed: () async {
                for (final line in parameters) {
                  await SerialService.sendCommand(line);
                  await Future.delayed(const Duration(milliseconds: 25));
                }
                if (context.mounted) {
                  showAppDialog(
                    context,
                    "Отправка завершена",
                    "Отправлено команд: ${parameters.length}",
                  );
                }
              },
              icon: const Icon(Icons.send_rounded, size: 18),
              label: const Text(
                "Применить",
                style: TextStyle(fontWeight: FontWeight.bold),
              ),
              style: ElevatedButton.styleFrom(
                backgroundColor: Colors.blueAccent,
                foregroundColor: Colors.white,
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class XFireTextHexCard extends StatefulWidget {
  final String title;
  final String commandName;
  final String initialValue;
  final ValueChanged<String> onChanged;
  final ValueChanged<String> onSubmitEnd;

  const XFireTextHexCard({
    super.key,
    required this.title,
    required this.commandName,
    required this.initialValue,
    required this.onChanged,
    required this.onSubmitEnd,
  });

  @override
  State<XFireTextHexCard> createState() => _XFireTextHexCardState();
}

class _XFireTextHexCardState extends State<XFireTextHexCard> {
  late final TextEditingController _ctrl;

  @override
  void initState() {
    super.initState();
    _ctrl = TextEditingController(text: widget.initialValue);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 5.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white10),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: Text(
                    widget.title,
                    style: const TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.w600,
                      color: Colors.white,
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                _cmdBadge(widget.commandName),
              ],
            ),
            const SizedBox(height: 10),
            TextField(
              controller: _ctrl,
              style: const TextStyle(fontFamily: 'monospace', fontSize: 15),
              onChanged: widget.onChanged,
              onSubmitted: widget.onSubmitEnd,
            ),
          ],
        ),
      ),
    );
  }
}

class XFireFlashCard extends StatefulWidget {
  final String title;
  final String targetName;
  final Future<void> Function(
      void Function(String status, double progress) onProgress) onFlash;

  const XFireFlashCard({
    super.key,
    required this.title,
    required this.targetName,
    required this.onFlash,
  });

  @override
  State<XFireFlashCard> createState() => _XFireFlashCardState();
}

class _XFireFlashCardState extends State<XFireFlashCard> {
  bool _running = false;
  String _status = "Готов к прошивке";
  double _progress = 0.0;

  Future<void> _startFlash() async {
    if (_running) return;
    setState(() {
      _running = true;
      _status = "Запуск...";
      _progress = 0.0;
    });
    try {
      await widget.onFlash((msg, pct) {
        if (!mounted) return;
        setState(() {
          _status = msg;
          _progress = pct;
        });
      });
      if (mounted) {
        showAppDialog(
            context, "DFU готово", "${widget.targetName}: прошивка записана.");
      }
    } catch (e) {
      if (mounted) {
        showAppDialog(context, "Ошибка DFU", e.toString(), isError: true);
      }
    } finally {
      if (mounted) {
        setState(() => _running = false);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 6.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: _xAlpha(Colors.amberAccent, 0.35)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              widget.title,
              style: const TextStyle(
                fontSize: 16,
                fontWeight: FontWeight.bold,
                color: Colors.amberAccent,
                height: 1.3,
              ),
            ),
            const SizedBox(height: 8),
            Text(
              _status,
              style: const TextStyle(
                  fontFamily: 'monospace', fontSize: 13, color: Colors.white70),
            ),
            const SizedBox(height: 8),
            LinearProgressIndicator(
              value: _progress.clamp(0.0, 1.0),
              color: Colors.amberAccent,
              backgroundColor: Colors.white12,
            ),
            const SizedBox(height: 12),
            SizedBox(
              width: double.infinity,
              child: ElevatedButton.icon(
                onPressed: _running ? null : _startFlash,
                icon: const Icon(Icons.system_update_alt),
                label: Text(
                  _running ? "Прошивка..." : "Начать прошивку DFU",
                  style: const TextStyle(fontWeight: FontWeight.bold),
                ),
                style: ElevatedButton.styleFrom(
                  backgroundColor: Colors.amberAccent,
                  foregroundColor: Colors.black,
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class PidAxisCardWidget extends StatefulWidget {
  final String axisName;
  final String kpCmd;
  final String kiCmd;
  final String kdCmd;
  final double kp;
  final double ki;
  final double kd;
  final double kpMin;
  final double kpMax;
  final double kiMin;
  final double kiMax;
  final double kdMin;
  final double kdMax;
  final int kpDecimals;
  final int kiDecimals;
  final int kdDecimals;
  final void Function(double kp, double ki, double kd) onUpdate;

  const PidAxisCardWidget({
    super.key,
    required this.axisName,
    required this.kpCmd,
    required this.kiCmd,
    required this.kdCmd,
    required this.kp,
    required this.ki,
    required this.kd,
    required this.kpMin,
    required this.kpMax,
    required this.kiMin,
    required this.kiMax,
    required this.kdMin,
    required this.kdMax,
    required this.kpDecimals,
    required this.kiDecimals,
    required this.kdDecimals,
    required this.onUpdate,
  });

  @override
  State<PidAxisCardWidget> createState() => _PidAxisCardWidgetState();
}

class _PidAxisCardWidgetState extends State<PidAxisCardWidget> {
  late double _kp;
  late double _ki;
  late double _kd;

  @override
  void initState() {
    super.initState();
    _kp = widget.kp;
    _ki = widget.ki;
    _kd = widget.kd;
  }

  @override
  void didUpdateWidget(covariant PidAxisCardWidget oldWidget) {
    super.didUpdateWidget(oldWidget);
    _kp = widget.kp;
    _ki = widget.ki;
    _kd = widget.kd;
  }

  @override
  Widget build(BuildContext context) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 6.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white12),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              widget.axisName,
              style: const TextStyle(
                fontSize: 16,
                fontWeight: FontWeight.bold,
                color: Colors.amberAccent,
              ),
            ),
            const SizedBox(height: 8),
            _axisSlider(
                widget.kpCmd, _kp, widget.kpMin, widget.kpMax, widget.kpDecimals,
                (v) => setState(() => _kp = v)),
            _axisSlider(
                widget.kiCmd, _ki, widget.kiMin, widget.kiMax, widget.kiDecimals,
                (v) => setState(() => _ki = v)),
            _axisSlider(
                widget.kdCmd, _kd, widget.kdMin, widget.kdMax, widget.kdDecimals,
                (v) => setState(() => _kd = v)),
            Align(
              alignment: Alignment.centerRight,
              child: ElevatedButton(
                onPressed: () => widget.onUpdate(
                  double.parse(_kp.toStringAsFixed(widget.kpDecimals)),
                  double.parse(_ki.toStringAsFixed(widget.kiDecimals)),
                  double.parse(_kd.toStringAsFixed(widget.kdDecimals)),
                ),
                style: ElevatedButton.styleFrom(
                  backgroundColor: Colors.blueAccent,
                  foregroundColor: Colors.white,
                ),
                child: const Text("Применить ось"),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _axisSlider(
    String label,
    double val,
    double min,
    double max,
    int decimals,
    ValueChanged<double> onChg,
  ) {
    final safeVal = val.clamp(min, max);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          "$label: ${safeVal.toStringAsFixed(decimals)}",
          style: const TextStyle(
              fontFamily: 'monospace', fontSize: 13, color: Colors.white70),
        ),
        Slider(
          value: safeVal,
          min: min,
          max: max,
          divisions: 200,
          activeColor: Colors.blueAccent,
          inactiveColor: Colors.white24,
          onChanged: onChg,
        ),
      ],
    );
  }
}

// ==========================================
// КАЛЬКУЛЯТОР РАДИОКАНАЛА И АНТЕНН
// ==========================================
class RtxLinkCalculatorCard extends StatelessWidget {
  final String title;
  final Color themeColor;
  final double currentFreqMhz;
  final double sensitivity;
  final double distKm;
  final double bitRate;
  final double sensitivityProgress;
  final double bitRateProgress;

  const RtxLinkCalculatorCard({
    super.key,
    required this.title,
    required this.themeColor,
    required this.currentFreqMhz,
    required this.sensitivity,
    required this.distKm,
    required this.bitRate,
    required this.sensitivityProgress,
    required this.bitRateProgress,
  });

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: const Color(0xFF1C1C1E),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: _xAlpha(themeColor, 0.45)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            "$title (${currentFreqMhz.toStringAsFixed(1)} МГц)",
            style: TextStyle(
                color: themeColor, fontWeight: FontWeight.bold, fontSize: 15),
          ),
          const SizedBox(height: 8),
          Text(
            "Чувствительность: ${sensitivity.toStringAsFixed(1)} дБм | Дистанция: ${distKm.toStringAsFixed(1)} км | Скорость: ${bitRate.toStringAsFixed(0)} бит/с",
            style: const TextStyle(
                fontFamily: 'monospace', fontSize: 12, color: Colors.white70),
          ),
          const SizedBox(height: 8),
          LinearProgressIndicator(
            value: sensitivityProgress.clamp(0.0, 1.0),
            color: themeColor,
            backgroundColor: Colors.white12,
          ),
          const SizedBox(height: 6),
          LinearProgressIndicator(
            value: bitRateProgress.clamp(0.0, 1.0),
            color: Colors.greenAccent,
            backgroundColor: Colors.white12,
          ),
        ],
      ),
    );
  }
}

class DipoleAntennaBlock extends StatelessWidget {
  final bool hasProtectiveSleeve;
  final double sleeveThicknessMm;
  final double dipoleTubeDiameterMm;
  final double dipoleTopWireSqMm;
  final Map<String, dynamic> antResults;
  final ValueChanged<bool> onSleeveToggle;
  final ValueChanged<double> onSleeveThickChanged;
  final ValueChanged<double> onTubeDiamChanged;
  final ValueChanged<double> onTopWireChanged;

  const DipoleAntennaBlock({
    super.key,
    required this.hasProtectiveSleeve,
    required this.sleeveThicknessMm,
    required this.dipoleTubeDiameterMm,
    required this.dipoleTopWireSqMm,
    required this.antResults,
    required this.onSleeveToggle,
    required this.onSleeveThickChanged,
    required this.onTubeDiamChanged,
    required this.onTopWireChanged,
  });

  @override
  Widget build(BuildContext context) {
    final topMm = (antResults['dipoleArmTopMm'] as double?) ?? 0.0;
    final botMm = (antResults['dipoleArmBotMm'] as double?) ?? 0.0;
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 6.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white12),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              "Диполь (расчёт плеч)",
              style: TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.bold,
                  color: Colors.amberAccent),
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: const Text("Защитная термоусадка/оболочка",
                  style: TextStyle(fontSize: 14)),
              value: hasProtectiveSleeve,
              onChanged: onSleeveToggle,
            ),
            Text(
                "Толщина оболочки: ${sleeveThicknessMm.toStringAsFixed(1)} мм"),
            Slider(
              value: sleeveThicknessMm.clamp(0.2, 5.0),
              min: 0.2,
              max: 5.0,
              onChanged: onSleeveThickChanged,
            ),
            Text("Диаметр трубки: ${dipoleTubeDiameterMm.toStringAsFixed(1)} мм"),
            Slider(
              value: dipoleTubeDiameterMm.clamp(1.0, 10.0),
              min: 1.0,
              max: 10.0,
              onChanged: onTubeDiamChanged,
            ),
            Text(
                "Сечение верхнего провода: ${dipoleTopWireSqMm.toStringAsFixed(1)} мм²"),
            Slider(
              value: dipoleTopWireSqMm.clamp(0.2, 6.0),
              min: 0.2,
              max: 6.0,
              onChanged: onTopWireChanged,
            ),
            Text(
              "Плечи: верх ${topMm.toStringAsFixed(1)} мм, низ ${botMm.toStringAsFixed(1)} мм",
              style: const TextStyle(
                  fontFamily: 'monospace', color: Colors.greenAccent),
            ),
          ],
        ),
      ),
    );
  }
}

class KharchenkoAntennaBlock extends StatelessWidget {
  final double kharchenkoWireSqMm;
  final Map<String, dynamic> antResults;
  final ValueChanged<double> onKharcChanged;

  const KharchenkoAntennaBlock({
    super.key,
    required this.kharchenkoWireSqMm,
    required this.antResults,
    required this.onKharcChanged,
  });

  @override
  Widget build(BuildContext context) {
    final sideMm = (antResults['kharchenkoSideMm'] as double?) ?? 0.0;
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 11.0, vertical: 6.0),
      color: const Color(0xFF1A1A1E),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: const BorderSide(color: Colors.white12),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              "Антенна Харченко (биквадрат)",
              style: TextStyle(
                  fontSize: 16,
                  fontWeight: FontWeight.bold,
                  color: Colors.amberAccent),
            ),
            const SizedBox(height: 6),
            Text(
                "Сечение провода: ${kharchenkoWireSqMm.toStringAsFixed(1)} мм²"),
            Slider(
              value: kharchenkoWireSqMm.clamp(0.5, 10.0),
              min: 0.5,
              max: 10.0,
              onChanged: onKharcChanged,
            ),
            Text(
              "Сторона ромба: ${sideMm.toStringAsFixed(1)} мм",
              style: const TextStyle(
                  fontFamily: 'monospace', color: Colors.greenAccent),
            ),
          ],
        ),
      ),
    );
  }
}

// ==========================================
// ХУДОЖНИКИ АВИАГОРИЗОНТА И ШКАЛ HUD
// ==========================================
class ArtificialHorizonPainter extends CustomPainter {
  final double roll;
  final double pitch;

  const ArtificialHorizonPainter({required this.roll, required this.pitch});

  @override
  void paint(Canvas canvas, Size size) {
    final center = Offset(size.width / 2, size.height / 2);
    final radius = math.min(size.width, size.height) / 2;

    canvas.save();
    canvas.clipPath(
        Path()..addOval(Rect.fromCircle(center: center, radius: radius)));
    canvas.translate(center.dx, center.dy);
    canvas.rotate(-roll);

    final pitchOffset = (pitch * 57.2958) * 1.4;
    final skyPaint = Paint()..color = const Color(0xFF12355B);
    final groundPaint = Paint()..color = const Color(0xFF3E2723);
    final linePaint = Paint()
      ..color = Colors.white
      ..strokeWidth = 2.0;

    canvas.drawRect(
      Rect.fromLTWH(-radius * 2, -radius * 2, radius * 4, radius * 2 + pitchOffset),
      skyPaint,
    );
    canvas.drawRect(
      Rect.fromLTWH(-radius * 2, pitchOffset, radius * 4, radius * 4),
      groundPaint,
    );
    canvas.drawLine(Offset(-radius * 1.5, pitchOffset),
        Offset(radius * 1.5, pitchOffset), linePaint);
    canvas.restore();

    canvas.drawCircle(
      center,
      radius,
      Paint()
        ..color = Colors.white24
        ..style = PaintingStyle.stroke
        ..strokeWidth = 1.5,
    );
  }

  @override
  bool shouldRepaint(covariant ArtificialHorizonPainter oldDelegate) =>
      oldDelegate.roll != roll || oldDelegate.pitch != pitch;
}

class YawHudScalePainter extends CustomPainter {
  final double value;
  final double minVal;
  final double maxVal;
  final bool isTop;

  const YawHudScalePainter({
    required this.value,
    required this.minVal,
    required this.maxVal,
    required this.isTop,
  });

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = Colors.white54
      ..strokeWidth = 1.2;
    final midX = size.width / 2;
    canvas.drawLine(
        Offset(midX, 0),
        Offset(midX, size.height),
        Paint()
          ..color = Colors.amberAccent
          ..strokeWidth = 1.8);
    for (int i = -4; i <= 4; i++) {
      final x = midX + i * 24.0;
      if (x >= 0 && x <= size.width) {
        canvas.drawLine(
          Offset(x, isTop ? 8 : 0),
          Offset(x, isTop ? size.height : size.height - 8),
          paint,
        );
      }
    }
  }

  @override
  bool shouldRepaint(covariant YawHudScalePainter oldDelegate) =>
      oldDelegate.value != value || oldDelegate.isTop != isTop;
}

class PitchHudScalePainter extends CustomPainter {
  final double value;
  final double minVal;
  final double maxVal;
  final bool isLeftSide;

  const PitchHudScalePainter({
    required this.value,
    required this.minVal,
    required this.maxVal,
    required this.isLeftSide,
  });

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = Colors.white54
      ..strokeWidth = 1.2;
    final midY = size.height / 2;
    final xAnchor = isLeftSide ? size.width - 6 : 6.0;
    for (int i = -3; i <= 3; i++) {
      final y = midY + i * 22.0;
      if (y >= 0 && y <= size.height) {
        canvas.drawLine(Offset(xAnchor - 8, y), Offset(xAnchor + 8, y), paint);
      }
    }
  }

  @override
  bool shouldRepaint(covariant PitchHudScalePainter oldDelegate) =>
      oldDelegate.value != value || oldDelegate.isLeftSide != isLeftSide;
}
