import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'xlib.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const XfireDfuHidApp());
}

class XfireDfuHidApp extends StatelessWidget {
  const XfireDfuHidApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'XFire DFU and HID',
      theme: ThemeData.dark(useMaterial3: true),
      home: const DfuHidScreen(),
    );
  }
}

class DfuHidScreen extends StatefulWidget {
  const DfuHidScreen({super.key});

  @override
  State createState() {
    return _DfuHidScreenState();
  }
}

class _DfuHidScreenState extends State {
  bool busy = false;
  String dfuInfo = 'DFU: idle';
  List hidDevices = [];
  String assetPath = 'assets/fc401.bin';
  List logs = [];

  void logLine(String text) {
    setState(() {
      final t = DateTime.now().toIso8601String().substring(11, 19);
      logs.add('[$t] $text');
    });
  }

  Future runDfuDiag() async {
    setState(() {
      busy = true;
    });
    logLine('DFU diag start');
    final res = await XlibBridge.diagDfu();
    setState(() {
      dfuInfo = res.toString();
      busy = false;
    });
    logLine(dfuInfo);
  }

  Future runHidDiag() async {
    setState(() {
      busy = true;
    });
    logLine('HID diag start');
    final res = await XlibBridge.diagAllHid(onRx: logLine);
    final list = res is List ? res : [res.toString()];
    setState(() {
      hidDevices = list;
      busy = false;
    });
    logLine('USB entries count: ${list.length}');
    for (final item in list) {
      logLine('USB: $item');
    }
  }

  Future runHidDisconnect() async {
    setState(() {
      busy = true;
    });
    final res = await XlibBridge.disconnectHid();
    setState(() {
      busy = false;
    });
    logLine('HID disconnect: $res');
  }

  Future runFlashFc401() async {
    setState(() {
      busy = true;
    });
    try {
      logLine('Loading asset: $assetPath');
      final ByteData bd = await rootBundle.load(assetPath);
      final Uint8List bytes = bd.buffer.asUint8List(
        bd.offsetInBytes,
        bd.lengthInBytes,
      );
      if (bytes.isEmpty) {
        logLine('Asset empty: $assetPath');
        setState(() {
          busy = false;
        });
        return;
      }
      logLine('Flashing $assetPath (${bytes.length} bytes) at 0x08000000');
      final ok = await XlibBridge.flashFc401(
        bytes,
        startAddress: 0x08000000,
        onProgress: logLine,
      );
      logLine('Flash result: $ok');
    } catch (e) {
      logLine('Asset flash error: $e');
    } finally {
      setState(() {
        busy = false;
      });
    }
  }

  Future copyLogs() async {
    final fullText = logs.join('\n');
    await Clipboard.setData(ClipboardData(text: fullText));
    logLine('Logs copied to clipboard (${logs.length} lines)');
  }

  @override
  void dispose() {
    XlibBridge.disconnectHid();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('DFU and HID Diag'),
      ),
      body: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            TextField(
              controller: TextEditingController(text: assetPath),
              decoration: const InputDecoration(
                labelText: 'Asset path to fc401.bin',
                border: OutlineInputBorder(),
              ),
              onChanged: (v) {
                assetPath = v.trim();
              },
            ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                ElevatedButton(
                  onPressed: busy ? null : runDfuDiag,
                  child: const Text('DFU Diag'),
                ),
                ElevatedButton(
                  onPressed: busy ? null : runHidDiag,
                  child: const Text('HID Diag'),
                ),
                ElevatedButton(
                  onPressed: busy ? null : runHidDisconnect,
                  child: const Text('HID Stop'),
                ),
                ElevatedButton(
                  onPressed: busy ? null : runFlashFc401,
                  child: const Text('Flash fc401.bin'),
                ),
                ElevatedButton(
                  onPressed: logs.isEmpty ? null : copyLogs,
                  child: const Text('Copy Log'),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Card(
              child: Padding(
                padding: const EdgeInsets.all(10),
                child: Text(dfuInfo),
              ),
            ),
            const SizedBox(height: 6),
            Text('USB / HID Devices (${hidDevices.length}):'),
            SizedBox(
              height: 95,
              child: ListView.builder(
                itemCount: hidDevices.length,
                itemBuilder: (ctx, i) {
                  return Text(
                    '- ${hidDevices[i]}',
                    style: const TextStyle(fontSize: 12),
                  );
                },
              ),
            ),
            const Divider(),
            const Text('Logs:'),
            Expanded(
              child: ListView.builder(
                itemCount: logs.length,
                itemBuilder: (ctx, i) {
                  return Text(
                    logs[i],
                    style: const TextStyle(fontFamily: 'monospace', fontSize: 12),
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
  }
}
