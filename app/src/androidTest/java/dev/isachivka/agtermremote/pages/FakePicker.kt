package dev.isachivka.agtermremote.pages

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat

/** The system's picker, which answers when the test says so. */
class FakePicker : ActivityResultRegistryOwner {
    @Volatile var asked = 0
        private set
    @Volatile private var request = 0

    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            request = requestCode
            asked++
        }
    }

    /** What the owner chose, or nothing. */
    fun choose(files: List<Uri>) {
        val data = files.takeIf { it.isNotEmpty() }?.let { all ->
            Intent().apply { clipData = ClipData.newRawUri(null, all[0]).apply { all.drop(1).forEach { addItem(ClipData.Item(it)) } } }
        }
        Handler(Looper.getMainLooper()).post { activityResultRegistry.dispatchResult(request, if (data == null) Activity.RESULT_CANCELED else Activity.RESULT_OK, data) }
    }
}

@Composable
fun Choosing(picker: FakePicker, content: @Composable () -> Unit) = CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker, content = content)
