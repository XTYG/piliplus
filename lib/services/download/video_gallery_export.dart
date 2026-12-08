import 'dart:io';

import 'package:PiliPlus/models_new/download/bili_download_entry_info.dart';
import 'package:PiliPlus/plugin/pl_player/models/data_source.dart';
import 'package:PiliPlus/utils/device_utils.dart';
import 'package:PiliPlus/utils/image_utils.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_smart_dialog/flutter_smart_dialog.dart';

abstract final class VideoGalleryExport {
  static const _channel = MethodChannel('com.example.piliplus/video_gallery');
  static final _invalidFileName = RegExp(r'[\x00-\x1f\x7f\\/:*?"<>|]');
  static bool _isSaving = false;

  static Future<void> save(BiliDownloadEntryInfo entry) async {
    if ((!Platform.isAndroid && !Platform.isIOS) || _isSaving) return;

    final typeTag = entry.typeTag;
    if (!entry.isCompleted || typeTag == null) {
      SmartDialog.showToast('缓存尚未完成');
      return;
    }

    _isSaving = true;
    bool loading = false;
    try {
      final source = FileSource(
        dir: entry.entryDirPath,
        typeTag: typeTag,
        isMp4: entry.mediaType == 1,
        hasDashAudio: entry.hasDashAudio,
      );
      final audioPath = source.audioSource;
      if (!File(source.videoSource).existsSync() ||
          (audioPath != null && !File(audioPath).existsSync())) {
        SmartDialog.showToast('缓存文件缺失，请重新缓存');
        return;
      }

      if (Platform.isAndroid &&
          DeviceUtils.sdkInt < 29 &&
          !await ImageUtils.requestPer()) {
        return;
      }

      final title = entry.showTitle.replaceAll(_invalidFileName, '_').trim();
      // Leave room for the extension and any suffix added by the media library.
      final baseName = String.fromCharCodes(title.runes.take(55));
      SmartDialog.showLoading(msg: '正在保存到相册', clickMaskDismiss: false);
      loading = true;
      await _channel.invokeMethod<void>('saveVideo', {
        'videoPath': source.videoSource,
        'audioPath': ?audioPath,
        'isDash': !source.isMp4,
        'fileName': '${baseName.isEmpty ? 'PiliPlus' : baseName}.mp4',
      });
      SmartDialog.showToast('已保存到相册');
    } on PlatformException catch (error) {
      debugPrint('Save cached video to gallery: $error');
      SmartDialog.showToast(switch (error.code) {
        'permission_denied' => '请在系统设置中允许 PiliPlus 添加照片和视频',
        'unsupported_media' => '当前设备无法导出此编码的视频，可尝试用 AVC 编码重新缓存',
        'missing_file' => '缓存文件缺失，请重新缓存',
        _ => '保存失败，请检查手机存储空间后重试',
      });
    } catch (error) {
      debugPrint('Save cached video to gallery: $error');
      SmartDialog.showToast('保存到相册失败');
    } finally {
      if (loading) await SmartDialog.dismiss(status: SmartStatus.loading);
      _isSaving = false;
    }
  }
}
