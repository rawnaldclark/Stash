# Mornye's engine (libstash_mornye_jni.so, rust/src/lib.rs) exports its functions as
# Java_com_stash_core_mornye_MornyeNative_<method>, so this class and its native methods must keep exactly these
# names whenever the app is shrunk.
-keep class com.stash.core.mornye.MornyeNative { native <methods>; }
