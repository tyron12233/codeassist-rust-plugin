package dev.codeassist.rust

import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.FacetData
import dev.ide.model.template.ProjectScaffold
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.model.template.TemplateCategory
import dev.ide.model.template.TemplateId
import dev.ide.model.template.TemplateParameter

/** An Android app whose activity calls a Rust function through JNI. */
class RustAppTemplate(private val sdk: RustSdk) : ProjectTemplate {
    override val id = TemplateId("rust-android-app")
    override val displayName = "Rust Android App"
    override val description = "An Android app in Kotlin or Java that calls Rust through JNI, built on the device."
    override val category = TemplateCategory.ANDROID
    override val iconId = "module.android"

    override fun parameters(): List<TemplateParameter> = listOf(
        TemplateParameter.Choice(
            key = LANGUAGE,
            label = "Language",
            options = listOf(TemplateParameter.Choice.Option("kotlin", "Kotlin"), TemplateParameter.Choice.Option("java", "Java")),
            help = "The language of the app's own code.",
        ),
        TemplateParameter.Choice(
            key = MIN_SDK,
            label = "Minimum SDK",
            options = listOf(
                TemplateParameter.Choice.Option("26", "API 26 (Android 8.0)"),
                TemplateParameter.Choice.Option("29", "API 29 (Android 10)"),
                TemplateParameter.Choice.Option("33", "API 33 (Android 13)"),
            ),
            help = "The lowest Android version the app supports.",
        ),
    )

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val pkg = args.packageName
        val kotlin = args.string(LANGUAGE, "kotlin") == "kotlin"
        val crate = CargoPackages.packageName(args.name)
        val library = crate.replace('-', '_')
        val facet = RustFacet(abis = listOf(sdk.hostAbi.abiName))
        scaffold.workspace.beginModification().apply {
            addProject(args.name, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }
        scaffold.workspace.projects.first { it.name == args.name }.beginModification().apply {
            addModule("app", scaffold.moduleType("android-app")).apply {
                languageLevel = scaffold.languageLevel
                // A file outside every declared root belongs to no module, and the project tree does not show it.
                addContentRoot("main", facet.crate, setOf(ContentRole.SOURCE))
                putFacetData(FacetData("rust", RustFacetCodec.encode(facet)))
                putFacetData(FacetData("android", mapOf("namespace" to pkg, "compileSdk" to 36, "minSdk" to args.int(MIN_SDK, 26), "targetSdk" to 36)))
            }
            commit()
        }
        val path = pkg.replace('.', '/')
        if (kotlin) scaffold.writeText("app/src/main/kotlin/$path/MainActivity.kt", kotlinActivity(pkg, library))
        else scaffold.writeText("app/src/main/java/$path/MainActivity.java", javaActivity(pkg, library))
        scaffold.writeText("app/${facet.crate}/${CargoToml.FILE}", manifest(crate))
        // With every version settled and its crates in the plugin, the first build needs no network.
        lock(crate)?.let { scaffold.writeText("app/${facet.crate}/Cargo.lock", it) }
        scaffold.writeText("app/${facet.crate}/src/lib.rs", source(pkg))
        scaffold.writeText("app/src/main/AndroidManifest.xml", androidManifest(pkg))
        scaffold.writeText("app/src/main/res/values/strings.xml", strings(args.name))
        scaffold.writeText(".gitignore", "build/\ntarget/\n")
    }

    companion object {
        private const val LANGUAGE = "language"
        private const val MIN_SDK = "minSdk"

        /** The name the JVM looks for: `_` in a name is `_1`, and what is no letter or digit is `_0` and its code. */
        internal fun jniName(className: String, method: String): String {
            fun mangle(name: String) = name.map { c ->
                when {
                    c == '.' -> "_"
                    c == '_' -> "_1"
                    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' -> "$c"
                    else -> "_0%04x".format(c.code)
                }
            }.joinToString("")
            return "Java_${mangle(className)}_${mangle(method)}"
        }

        /** What tools/rust-toolchain/starter-crates.sh printed for the manifest below. */
        internal fun lock(crate: String): String? = RustAppTemplate::class.java.classLoader?.getResourceAsStream("android-cargo.lock")
            ?.use { String(it.readBytes()) }?.replace("\"app-crate-name\"", "\"$crate\"")

        internal fun manifest(crate: String) = """
            [package]
            name = "$crate"
            version = "0.1.0"
            edition = "2024"

            [lib]
            # The kind of library Android loads.
            crate-type = ["cdylib"]

            [dependencies]
            jni = "0.22"
        """.trimIndent() + "\n"

        internal fun source(pkg: String) = """
            use jni::EnvUnowned;
            use jni::errors::{Error, ThrowRuntimeExAndDefault};
            use jni::objects::{JObject, JString};

            fn greeting(name: &str) -> String {
                format!("Hello, {name}, from Rust")
            }

            /// `MainActivity.greet`. The name is how Android finds it: Java, the class, then the method.
            #[unsafe(no_mangle)]
            pub extern "system" fn ${jniName("$pkg.MainActivity", "greet")}<'caller>(
                mut env: EnvUnowned<'caller>,
                _this: JObject<'caller>,
                name: JString<'caller>,
            ) -> JString<'caller> {
                env.with_env(|env| -> Result<_, Error> {
                    let name = name.to_string();
                    JString::from_str(env, greeting(&name))
                })
                .resolve::<ThrowRuntimeExAndDefault>()
            }
        """.trimIndent() + "\n"

        private fun kotlinActivity(pkg: String, library: String) = """
            package $pkg

            import android.app.Activity
            import android.os.Bundle
            import android.view.Gravity
            import android.widget.TextView

            class MainActivity : Activity() {

                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    setContentView(TextView(this).apply {
                        text = greet("Android")
                        textSize = 22f
                        gravity = Gravity.CENTER
                    })
                }

                /** Written in Rust, in app/src/main/rust/src/lib.rs. */
                private external fun greet(name: String): String

                companion object {
                    init {
                        System.loadLibrary("$library")
                    }
                }
            }
        """.trimIndent() + "\n"

        private fun javaActivity(pkg: String, library: String) = """
            package $pkg;

            import android.app.Activity;
            import android.os.Bundle;
            import android.view.Gravity;
            import android.widget.TextView;

            public class MainActivity extends Activity {

                static {
                    System.loadLibrary("$library");
                }

                @Override
                protected void onCreate(Bundle savedInstanceState) {
                    super.onCreate(savedInstanceState);
                    TextView text = new TextView(this);
                    text.setText(greet("Android"));
                    text.setTextSize(22f);
                    text.setGravity(Gravity.CENTER);
                    setContentView(text);
                }

                /** Written in Rust, in app/src/main/rust/src/lib.rs. */
                private native String greet(String name);
            }
        """.trimIndent() + "\n"

        private fun androidManifest(pkg: String) = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg">

                <application
                    android:label="@string/app_name"
                    android:theme="@android:style/Theme.Material.Light.DarkActionBar">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>

            </manifest>
        """.trimIndent() + "\n"

        private fun strings(name: String) = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <string name="app_name">${name.replace("&", "&amp;").replace("<", "&lt;").replace("'", "\\'")}</string>
            </resources>
        """.trimIndent() + "\n"
    }
}
