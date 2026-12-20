package com.thecfg.odd

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File

/** 앱 데이터 초기화. 복사해 둔 파일(저장 폴더의 결과물)은 건드리지 않는다. */
object DataReset {
    /** 앨범 정보 캐시(MusicBrainz) + 로그 + 이어듣기 위치 */
    fun clearCache(ctx: Context) {
        synchronized(MusicBrainz) { File(ctx.filesDir, "cd_cache.json").delete() }
        ResumeStore.clear(ctx)
        AppLog.clear()
        AppLog.i("데이터 초기화: 캐시·로그·이어듣기 기록 삭제")
    }

    /** 설정을 기본값으로. 저장 폴더 접근 권한도 반납한다 */
    fun resetSettings(ctx: Context, cfg: Settings) {
        val tree = cfg.outTree
        if (tree.isNotBlank()) {
            runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    Uri.parse(tree), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        }
        cfg.reset()
        AppLog.i("데이터 초기화: 설정을 기본값으로 되돌림")
    }

    fun clearCustom(ctx: Context) {
        CustomMeta.clearAll(ctx)
        AppLog.i("데이터 초기화: 직접 입력한 CD 정보 삭제")
    }
}

@Composable
fun ResetDialog(cfg: Settings, onSettingsReset: () -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    var confirm by remember { mutableStateOf(0) }        // 0: 없음, 1: 캐시·로그, 2: 설정, 3: 직접 입력 정보
    var msg by remember { mutableStateOf("") }
    val customN = remember(msg) { CustomMeta.count(ctx) }

    if (confirm != 0) {
        val (title, body) = when (confirm) {
            1 -> "캐시·로그를 지울까요?" to "앨범 정보 캐시, 로그, 이어듣기 기록이 지워져요. 필요하면 다시 만들어져요."
            2 -> "설정을 초기화할까요?" to "모든 설정이 기본값으로 돌아가고, 저장 폴더 지정도 풀려요. (이미 저장된 파일은 그대로예요)"
            else -> "직접 입력한 CD 정보를 모두 지울까요?" to "직접 입력한 앨범·아티스트·곡명 ${customN}장분이 지워지고 되돌릴 수 없어요. 현재 들어 있는 디스크는 다시 넣으면 반영돼요."
        }
        AlertDialog(
            onDismissRequest = { confirm = 0 },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton({
                    val c = confirm
                    confirm = 0
                    when (c) {
                        1 -> { DataReset.clearCache(ctx); msg = "캐시·로그를 지웠어요" }
                        2 -> { DataReset.resetSettings(ctx, cfg); onSettingsReset(); onClose() }
                        else -> { DataReset.clearCustom(ctx); msg = "직접 입력한 CD 정보를 지웠어요" }
                    }
                }) { Text("지우기") }
            },
            dismissButton = { TextButton({ confirm = 0 }) { Text("취소") } },
        )
    }

    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClose) { Text("닫기") } },
        title = { Text("데이터 초기화") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("캐시·로그", style = MaterialTheme.typography.labelMedium)
                Text("앨범 정보 캐시, 로그, 이어듣기 기록", style = MaterialTheme.typography.bodySmall)
                TextButton({ confirm = 1 }) { Text("지우기") }
                Spacer(Modifier.height(8.dp))
                Text("설정", style = MaterialTheme.typography.labelMedium)
                Text("모든 설정을 기본값으로 (저장 폴더 지정 포함)", style = MaterialTheme.typography.bodySmall)
                TextButton({ confirm = 2 }) { Text("초기화") }
                Spacer(Modifier.height(8.dp))
                Text("직접 입력한 CD 정보", style = MaterialTheme.typography.labelMedium)
                Text(if (customN == 0) "저장된 정보 없음" else "${customN}장분 · 삭제하면 되돌릴 수 없어요", style = MaterialTheme.typography.bodySmall)
                TextButton({ confirm = 3 }, enabled = customN > 0) { Text("전부 삭제") }
                if (msg.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
    )
}
