package app.eddy;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The starting files of a native app, written when it is created: a project that already builds, so the assistant
 * changes it instead of starting from nothing. The application id and version come from the build (Eddy passes them).
 */
final class NativeScaffold {
    private NativeScaffold() {}

    static Map<String, String> files(Projects.Project p) {
        switch (p.type) {
            case "kotlin": return kotlin(p);
            case "flutter": return flutter(p);
            case "react_native": return reactNative(p);
            default: return new LinkedHashMap<>();
        }
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static Map<String, String> kotlin(Projects.Project p) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("settings.gradle.kts", ""
                + "pluginManagement {\n    repositories { google(); mavenCentral(); gradlePluginPortal() }\n}\n"
                + "dependencyResolutionManagement {\n    repositories { google(); mavenCentral() }\n}\n"
                + "rootProject.name = \"" + p.id + "\"\ninclude(\":app\")\n");
        f.put("build.gradle.kts", ""
                + "plugins {\n"
                + "    id(\"com.android.application\") version \"8.7.3\" apply false\n"
                + "    id(\"org.jetbrains.kotlin.android\") version \"2.1.0\" apply false\n"
                + "    id(\"org.jetbrains.kotlin.plugin.compose\") version \"2.1.0\" apply false\n"
                + "}\n");
        f.put("gradle.properties", "android.useAndroidX=true\norg.gradle.jvmargs=-Xmx4g\nkotlin.code.style=official\n");
        f.put("app/build.gradle.kts", ""
                + "plugins {\n"
                + "    id(\"com.android.application\")\n"
                + "    id(\"org.jetbrains.kotlin.android\")\n"
                + "    id(\"org.jetbrains.kotlin.plugin.compose\")\n"
                + "}\n\n"
                + "android {\n"
                + "    namespace = \"" + p.packageName + "\"\n"
                + "    compileSdk = 35\n"
                + "    defaultConfig {\n"
                + "        // Eddy passes these when it builds: keep them\n"
                + "        applicationId = (findProperty(\"eddyApplicationId\") as String?) ?: \"" + p.packageName + "\"\n"
                + "        versionCode = ((findProperty(\"eddyVersionCode\") as String?) ?: \"1\").toInt()\n"
                + "        versionName = \"1.$versionCode\"\n"
                + "        minSdk = 28\n"
                + "        targetSdk = 35\n"
                + "    }\n"
                + "    buildTypes { release { isMinifyEnabled = false } }\n"
                + "    compileOptions {\n"
                + "        sourceCompatibility = JavaVersion.VERSION_17\n"
                + "        targetCompatibility = JavaVersion.VERSION_17\n"
                + "    }\n"
                + "    kotlinOptions { jvmTarget = \"17\" }\n"
                + "    buildFeatures { compose = true }\n"
                + "}\n\n"
                + "dependencies {\n"
                + "    val bom = platform(\"androidx.compose:compose-bom:2024.12.01\")\n"
                + "    implementation(bom)\n"
                + "    implementation(\"androidx.activity:activity-compose:1.9.3\")\n"
                + "    implementation(\"androidx.compose.material3:material3\")\n"
                + "    implementation(\"androidx.compose.ui:ui\")\n"
                + "    implementation(\"androidx.compose.ui:ui-tooling-preview\")\n"
                + "}\n");
        f.put("app/src/main/AndroidManifest.xml", ""
                + "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n"
                + "    <application\n"
                + "        android:label=\"" + esc(p.name) + "\"\n"
                + "        android:icon=\"@drawable/ic_launcher\"\n"
                + "        android:theme=\"@android:style/Theme.Material.NoActionBar\">\n"
                + "        <activity android:name=\".MainActivity\" android:exported=\"true\">\n"
                + "            <intent-filter>\n"
                + "                <action android:name=\"android.intent.action.MAIN\" />\n"
                + "                <category android:name=\"android.intent.category.LAUNCHER\" />\n"
                + "            </intent-filter>\n"
                + "        </activity>\n"
                + "    </application>\n"
                + "</manifest>\n");
        f.put("app/src/main/res/drawable/ic_launcher.xml", ""
                + "<vector xmlns:android=\"http://schemas.android.com/apk/res/android\" android:width=\"108dp\" "
                + "android:height=\"108dp\" android:viewportWidth=\"108\" android:viewportHeight=\"108\">\n"
                + "    <path android:fillColor=\"#" + String.format("%06X", p.color & 0xFFFFFF) + "\" "
                + "android:pathData=\"M0,0h108v108h-108z\" />\n"
                + "    <path android:fillColor=\"#FFFFFF\" android:pathData=\"M54,34a20,20 0,1 1,0 40a20,20 0,1 1,0 -40z\" />\n"
                + "</vector>\n");
        f.put("app/src/main/java/" + p.packageName.replace('.', '/') + "/MainActivity.kt", ""
                + "package " + p.packageName + "\n\n"
                + "import android.os.Bundle\n"
                + "import androidx.activity.ComponentActivity\n"
                + "import androidx.activity.compose.setContent\n"
                + "import androidx.activity.enableEdgeToEdge\n"
                + "import androidx.compose.foundation.layout.*\n"
                + "import androidx.compose.material3.*\n"
                + "import androidx.compose.runtime.*\n"
                + "import androidx.compose.ui.Alignment\n"
                + "import androidx.compose.ui.Modifier\n\n"
                + "class MainActivity : ComponentActivity() {\n"
                + "    override fun onCreate(savedInstanceState: Bundle?) {\n"
                + "        super.onCreate(savedInstanceState)\n"
                + "        enableEdgeToEdge()\n"
                + "        setContent {\n"
                + "            MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {\n"
                + "                Surface(Modifier.fillMaxSize()) {\n"
                + "                    Box(contentAlignment = Alignment.Center) { Text(\"" + esc(p.name) + "\", style = MaterialTheme.typography.headlineMedium) }\n"
                + "                }\n"
                + "            }\n"
                + "        }\n"
                + "    }\n"
                + "}\n");
        return f;
    }

    private static Map<String, String> flutter(Projects.Project p) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("pubspec.yaml", ""
                + "name: " + p.id + "\n"
                + "description: " + p.name.replace("\n", " ") + "\n"
                + "publish_to: none\n"
                + "version: 1.0.0+1\n"
                + "environment:\n  sdk: '>=3.4.0 <4.0.0'\n"
                + "dependencies:\n  flutter:\n    sdk: flutter\n"
                + "flutter:\n  uses-material-design: true\n");
        f.put("lib/main.dart", ""
                + "import 'package:flutter/material.dart';\n\n"
                + "void main() => runApp(const App());\n\n"
                + "class App extends StatelessWidget {\n"
                + "  const App({super.key});\n\n"
                + "  @override\n"
                + "  Widget build(BuildContext context) {\n"
                + "    return MaterialApp(\n"
                + "      title: '" + p.name.replace("'", "\\'") + "',\n"
                + "      theme: ThemeData(useMaterial3: true, colorSchemeSeed: const Color(0x"
                + String.format("%08X", p.color) + ")),\n"
                + "      darkTheme: ThemeData(useMaterial3: true, brightness: Brightness.dark, colorSchemeSeed: const Color(0x"
                + String.format("%08X", p.color) + ")),\n"
                + "      home: const Scaffold(body: Center(child: Text('" + p.name.replace("'", "\\'") + "'))),\n"
                + "    );\n"
                + "  }\n"
                + "}\n");
        return f;
    }

    private static Map<String, String> reactNative(Projects.Project p) {
        Map<String, String> f = new LinkedHashMap<>();
        f.put("package.json", ""
                + "{\n"
                + "  \"name\": \"" + p.id.replace('_', '-') + "\",\n"
                + "  \"version\": \"1.0.0\",\n"
                + "  \"main\": \"node_modules/expo/AppEntry.js\",\n"
                + "  \"private\": true,\n"
                + "  \"dependencies\": {\n"
                + "    \"expo\": \"~52.0.0\",\n"
                + "    \"expo-asset\": \"~11.0.0\",\n"
                + "    \"expo-build-properties\": \"~0.13.0\",\n"
                + "    \"expo-status-bar\": \"~2.0.0\",\n"
                + "    \"react\": \"18.3.1\",\n"
                + "    \"react-native\": \"0.76.5\"\n"
                + "  }\n"
                + "}\n");
        f.put("app.json", ""
                + "{\n  \"expo\": {\n"
                + "    \"name\": \"" + esc(p.name) + "\",\n"
                + "    \"slug\": \"" + p.id.replace('_', '-') + "\",\n"
                + "    \"version\": \"1.0.0\",\n"
                + "    \"orientation\": \"portrait\",\n"
                + "    \"userInterfaceStyle\": \"automatic\",\n"
                + "    \"android\": { \"package\": \"" + p.packageName + "\" },\n"
                + "    \"plugins\": [[\"expo-build-properties\", { \"android\": { \"kotlinVersion\": \"1.9.25\" } }]]\n"
                + "  }\n}\n");
        f.put("App.js", ""
                + "import { StatusBar } from 'expo-status-bar';\n"
                + "import { StyleSheet, Text, View, useColorScheme } from 'react-native';\n\n"
                + "export default function App() {\n"
                + "  const dark = useColorScheme() === 'dark';\n"
                + "  return (\n"
                + "    <View style={[styles.root, { backgroundColor: dark ? '#111' : '#fff' }]}>\n"
                + "      <Text style={{ fontSize: 24, color: dark ? '#fff' : '#111' }}>" + p.name.replace("<", "").replace("{", "") + "</Text>\n"
                + "      <StatusBar style=\"auto\" />\n"
                + "    </View>\n"
                + "  );\n"
                + "}\n\n"
                + "const styles = StyleSheet.create({ root: { flex: 1, alignItems: 'center', justifyContent: 'center' } });\n");
        return f;
    }
}
