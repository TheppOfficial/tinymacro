# Shizuku loads this Binder implementation by class name/constructor. The AIDL stubs are also
# referenced across the Shizuku process boundary and must retain their transaction methods.
-keep class com.thepp.tinymacro.shizuku.** { *; }
