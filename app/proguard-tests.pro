# Nur für die Testfassung: Die Gerätetests sind eine eigene APK und rufen Kotlin aus der App auf. R8 kennt sie nicht und würfe weg,
# was nur sie brauchen. Optimiert wird trotzdem.
-keep,allowoptimization class kotlin.** { *; }
-keep,allowoptimization class kotlinx.coroutines.** { *; }
-keep,allowoptimization class androidx.lifecycle.** { *; }
