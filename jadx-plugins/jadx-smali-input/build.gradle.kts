plugins {
	id("jadx-library")
}

dependencies {
	api(project(":jadx-core"))

	implementation(project(":jadx-plugins:jadx-dex-input"))

	implementation(libs.smali) {
		exclude(group = "com.beust", module = "jcommander") // exclude old jcommander namespace
		// only needed to generate the smali parser
		exclude(group = "org.antlr", module = "antlr")
		exclude(group = "org.antlr", module = "stringtemplate")
	}
	implementation(libs.antlr.runtime)
	implementation(libs.guava.jre) // force the latest version for smali
}
