# Native code in libtox4j-c.so looks up exception classes, their $Code enums,
# and their constructors by name via JNI (util/exceptions.cpp).
-keep class im.tox.tox4j.exceptions.ToxKilledException {
  public <init>(java.lang.String);
}
-keep class im.tox.tox4j.**.exceptions.** {
  *;
}
-keepclasseswithmembers class im.tox.tox4j.impl.jni.** {
  native <methods>;
}
