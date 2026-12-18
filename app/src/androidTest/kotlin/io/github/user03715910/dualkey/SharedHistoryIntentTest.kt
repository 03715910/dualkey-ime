package io.github.user03715910.dualkey

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.user03715910.dualkey.settings.sharedText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedHistoryIntentTest {
    private fun send(text: String="synthetic note")=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text)
    @Test fun plainTextAndMatchingClipAreAccepted() {
        assertEquals("synthetic note",sharedText(send()))
        assertEquals("synthetic note",sharedText(send().apply { clipData=ClipData.newPlainText(null,"synthetic note") }))
    }
    @Test fun explicitlyMarkedSensitiveIsNotParsed() {
        assertNull(sharedText(send().putExtra("android.content.extra.IS_SENSITIVE",true)))
        val clip=ClipData.newPlainText(null,"synthetic note")
        clip.description.extras=PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE",true) }
        assertNull(sharedText(send().apply { clipData=clip }))
    }
    @Test fun nonTextAndAttachmentAndDataUrisAreRejected() {
        val test=Uri.parse("content://example.invalid/test")
        assertNull(sharedText(send().setType("image/png")))
        assertNull(sharedText(send().putExtra(Intent.EXTRA_STREAM,test)))
        assertNull(sharedText(send().setDataAndType(test,"text/plain")))
        assertNull(sharedText(send().apply { clipData=ClipData.newRawUri(null,test) }))
    }
    @Test fun multipleAndAmbiguousDataRejected() {
        assertNull(sharedText(send().apply { action=Intent.ACTION_SEND_MULTIPLE }))
        val clip=ClipData.newPlainText(null,"synthetic note").apply { addItem(ClipData.Item("other")) }
        assertNull(sharedText(send().apply { clipData=clip }))
        assertNull(sharedText(send().apply { clipData=ClipData.newPlainText(null,"other") }))
        assertNull(sharedText(send().apply { clipData=ClipData.newIntent(null,Intent(Intent.ACTION_VIEW)) }))
    }
    @Test fun boundedStringWithoutSpans() {
        assertNull(sharedText(send("x".repeat(2001))))
        val styled=android.text.SpannableString("rich text")
        assertEquals("rich text",sharedText(send().putExtra(Intent.EXTRA_TEXT,styled)))
    }
}