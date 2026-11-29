import 'dart:async';
import 'dart:typed_data';
import 'package:flutter/services.dart';

class XlibClient {
  static const MethodChannel channel = MethodChannel('fc401/xlib_dfu_hid');

  static Future scanAllHid() async {
    try {
      final res = await channel.invokeMethod('scanAllHid');
      if (res == null) {
        return [];
      }
      return res;
    } on PlatformException catch (e) {
      return ['HID error: ${e.code} - ${e.message ?? ""}'];
    } catch (e) {
      return ['HID exception: $e'];
    }
  }

  static Future checkDfu() async {
    try {
      final res = await channel.invokeMethod('checkDfu');
      if (res == null) {
        return 'DFU: null';
      }
      return res.toString();
    } on PlatformException catch (e) {
      return 'DFU error: ${e.code} - ${e.message ?? ""}';
    } catch (e) {
      return 'DFU exception: $e';
    }
  }

  static Future flashFc401(
    Uint8List firmwareBytes, {
    int startAddress = 0x08000000,
    Function? onStatus,
  }) async {
    try {
      if (onStatus != null) {
        onStatus('Flashing fc401.bin (${firmwareBytes.length} bytes) at 0x${startAddress.toRadixString(16)}');
      }
      final res = await channel.invokeMethod('flashFc401', {
        'bytes': firmwareBytes,
        'address': startAddress,
        'name': 'fc401.bin',
      });
      final resultText = res == null ? 'DFU flash OK' : res.toString();
      if (onStatus != null) {
        onStatus(resultText);
      }
      return resultText;
    } on PlatformException catch (e) {
      final errText = 'DFU flash error [${e.code}]: ${e.message ?? ""}';
      if (onStatus != null) {
        onStatus(errText);
      }
      return errText;
    } catch (e) {
      final errText = 'DFU flash exception: $e';
      if (onStatus != null) {
        onStatus(errText);
      }
      return errText;
    }
  }
}
