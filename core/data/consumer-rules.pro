# TipJarModule reads the supporters URL from :app's BuildConfig by name (Class.forName + getField), so that :core:data
# needn't depend on :app. Nothing references the field directly, so R8 would remove it and the supporters list would
# stop refreshing.
-keep class com.stash.app.BuildConfig { public static final java.lang.String SUPPORTERS_JSON_URL; }

# Bouncy Castle (Stash accounts: Argon2id, P-256): only its lightweight API is used. Its JCE provider classes name
# javax.naming (LDAP certificate stores), which Android does not have; R8 removes those classes, so the names can go unresolved.
-dontwarn javax.naming.**
