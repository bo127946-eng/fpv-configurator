import 'dart:io';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'xlib.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const XlibFc401App());
}

class XlibFc401App extends StatelessWidget {
  const XlibFc401App({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'FC401 XLIB DFU HID',
      theme: ThemeData.dark(useMaterial3: true),
      home: const XlibHomeScreen(),
    );
  }
}

class XlibHomeScreen extends StatefulWidget {
  const XlibHomeScreen({super.key});

  @override
  State createState() {
    return _XlibHomeScreenState();
  }
}

class _XlibHomeScreenState extends State {
  bool running = false;
  String dfuReport = 'DFU: not run';
  List hidList = [];
  List logLines = [];
  String firmwarePath = '/sdcard/Download/fc401.bin';

  void addLog(String msg) {
    setState(() {
      final stamp = DateTime.now().toIso8601String().substring(11, 19);
      logLines.add('[$stamp] $msg');
    });
  }

  Future onDfuDiag() async {
    setState(() {
      running = true;
    });
    addLog('DFU diag start');
    final out = await XlibClient.checkDfu();
    setState(() {
      dfuReport = out;
      running = false;
    });
    addLog(out);
  }

  Future onHidDiag() async {
    setState(() {
      running = true;
    });
    addLog('HID scan start');
    final found = await XlibClient.scanAllHid();
    setState(() {
      hidList = found is List ? found : [found.toString()];
      running = false;
    });
    addLog('HID items: ${hidList.length}');
  }

  Future onFlashFc401() async {
    setState(() {
      running = true;
    });
    try {
      final f = File(firmwarePath);
      if (!await f.exists()) {
        addLog('Missing file: $firmwarePath');
        setState(() {
          running = false;
        });
        return;
      }
      final Uint8List data = await f.readAsBytes();
      if (data.isEmpty) {
        addLog('Empty file: $firmwarePath');
        setState(() {
          running = false;
        });
        return;
      }
      await XlibClient.flashFc401(
        data,
        startAddress: 0x08000000,
        onStatus: addLog,
      );
    } catch (e) {
      addLog('File error: $e');
    } finally {
      setState(() {
        running = false;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('FC401 DFU and HID'),
      ),
      body: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            TextField(
              controller: TextEditingController(text: firmwarePath),
              decoration: const InputDecoration(
                labelText: 'fc401.bin path',
                border: OutlineInputBorder(),
              ),
              onChanged: (v) {
                firmwarePath = v.trim();
              },
            ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                ElevatedButton(
                  onPressed: running ? null : onDfuDiag,
                  child: const Text('DFU Diag'),
                ),
                ElevatedButton(
                  onPressed: running ? null : onHidDiag,
                  child: const Text('HID Diag'),
                ),
                ElevatedButton(
                  onPressed: running ? null : onFlashFc401,
                  child: const Text('Flash fc401.bin'),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Card(
              child: Padding(
                padding: const EdgeInsets.all(10),
                child: Text(dfuReport),
              ),
            ),
            const SizedBox(height: 8),
            const Text('All HID Devices:'),
            SizedBox(
              height: 110,
              child: ListView.builder(
                itemCount: hidList.length,
                itemBuilder: (ctx, i) {
                  return Text('- ${hidList[i]}');
                },
              ),
            ),
            const Divider(),
            const Text('Logs:'),
            Expanded(
              child: ListView.builder(
                itemCount: logLines.length,
                itemBuilder: (ctx, i) {
                  return Text(
                    logLines[i],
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
