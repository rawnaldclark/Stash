# The USB audio driver (libstash_usbaudio_jni.so, jni/src/lib.rs) exports its functions as
# Java_com_stash_core_usbaudio_UsbAudioNative_<method> and makes UsbAudioException(String, String) by name, so the
# class, its native methods and that constructor must keep exactly these names whenever the app is shrunk.
-keep class com.stash.core.usbaudio.UsbAudioNative { native <methods>; }
-keep class com.stash.core.usbaudio.UsbAudioException { <init>(java.lang.String, java.lang.String); }
