package com.example.recordingmvp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TranscriptionNativePackagingTest {
    @Test fun packagedSherpaNativeLibraryCanLoad() {
        val recognizer = OfflineRecognizer::class.java
        // Initializing the wrapper loads sherpa-onnx-jni and its native dependencies.
        Class.forName(recognizer.name, true, recognizer.classLoader)
    }
}
