import 'dart:async';
import 'dart:typed_data';
import 'package:flutter/services.dart';

class XlibBridge {
  static const MethodChannel dfuChannel = MethodChannel('xfire/dfu');
  static const MethodChannel hidChannel = MethodChannel('xfire/hid');
  static const EventChannel hidRxChannel = EventChannel('xfire/hid_rx');

  static StreamSubscription? _rxSub;

  static Future diagDfu() async {
    try {
      final dev = await dfuChannel.invokeMethod('findDfuDevice');
      if (dev == null) {
        return 'DFU device not found';
      }
      var perm = false;
      if (dev is Map && dev['hasPermission'] == true) {
        perm = true;
      } else {
        final req = await dfuChannel.invokeMethod('requestDfuPermission');
        perm = req == true;
      }
      if (!perm) {
        return 'DFU found: $dev | permission: false';
      }
      final detail = await dfuChannel.invokeMethod('diagDfu');
      return detail == null ? 'DFU diag null' : detail.toString();
    } on PlatformException catch (e) {
      return 'DFU diag error [${e.code}]: ${e.message ?? ""}';
    } catch (e) {
      return 'DFU diag exception: $e';
    }
  }

  static Future diagAllHid({Function? onRx}) async {
    try {
      final all = await hidChannel.invokeMethod('scanAllHid');
      final list = all is List ? all : [];
      final xfireDev = await hidChannel.invokeMethod('findHidDevice');
      if (xfireDev != null) {
        var granted = false;
        if (xfireDev is Map && xfireDev['hasPermission'] == true) {
          granted = true;
        } else {
          final req = await hidChannel.invokeMethod('requestHidPermission');
          granted = req == true;
        }
        if (granted) {
          await hidChannel.invokeMethod('connectHid');
          await _rxSub?.cancel();
          _rxSub = hidRxChannel.receiveBroadcastStream().listen(
            (event) {
              if (onRx != null && event != null) {
                onRx('HID RX: $event');
              }
            },
            onError: (err) {
              if (onRx != null) {
                onRx('HID RX error: $err');
              }
            },
          );
        }
      }
      return list;
    } on PlatformException catch (e) {
      return ['HID diag error [${e.code}]: ${e.message ?? ""}'];
    } catch (e) {
      return ['HID diag exception: $e'];
    }
  }

  static Future disconnectHid() async {
    try {
      await _rxSub?.cancel();
      _rxSub = null;
      return await hidChannel.invokeMethod('disconnectHid');
    } on PlatformException catch (e) {
      return 'HID disconnect error [${e.code}]: ${e.message ?? ""}';
    } catch (e) {
      return 'HID disconnect exception: $e';
    }
  }

  static Future flashFc401(
    Uint8List firmware, {
    int startAddress = 0x08000000,
    Function? onProgress,
  }) async {
    dfuChannel.setMethodCallHandler((call) async {
      if (call.method == 'onDfuProgress' && onProgress != null) {
        final args = call.arguments;
        if (args is Map) {
          final st = args['status'] ?? '';
          final pr = args['progress'] ?? 0;
          onProgress('DFU [$pr]: $st');
        }
      }
      return null;
    });

    try {
      final res = await dfuChannel.invokeMethod('flashF411', {
        'firmware': firmware,
        'startAddress': startAddress,
      });
      return res;
    } on PlatformException catch (e) {
      if (onProgress != null) {
        onProgress('Flash error [${e.code}]: ${e.message ?? ""}');
      }
      return false;
    } catch (e) {
      if (onProgress != null) {
        onProgress('Flash exception: $e');
      }
      return false;
    } finally {
      dfuChannel.setMethodCallHandler(null);
    }
  }
}
