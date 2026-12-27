# Keep manifest components and the default ViewModel factory constructor.
-keep class pro.palash.nightshift.MainActivity { public <init>(); }
-keep class pro.palash.nightshift.AlertActionActivity { public <init>(); }
-keep class pro.palash.nightshift.AlertService { public <init>(); }
-keep class pro.palash.nightshift.SessionHolder { public <init>(...); }

# OkHttp and Compose supply their own consumer rules. Preserve annotation and
# enclosing-method metadata without disabling shrinking for either library.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
-keepclassmembers class ** { @androidx.compose.runtime.Composable <methods>; }
