plugins { `java-library` }
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}
dependencies {
    api("org.bouncycastle:bcprov-jdk18on:1.87")
    api("org.apache.commons:commons-lang3:3.20.0")
    api("dnsjava:dnsjava:3.7.1")
    api("org.ini4j:ini4j:0.5.1")
    testImplementation("junit:junit:4.13.2")
}
