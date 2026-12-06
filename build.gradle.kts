plugins {
    id("java")
    id("application")
}

group = "org.example"
version = "1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("net.dv8tion:JDA:6.7.0")                       // must be 6.3.0 or newer
    implementation("club.minnced:jdave-api:0.1.8")
    implementation("club.minnced:jdave-native-win-x86-64:0.1.8")    // your PC
    implementation("club.minnced:jdave-native-linux-x86-64:0.1.8")  // the server
    implementation("org.slf4j:slf4j-simple:2.0.20")
}

application {
    mainClass.set("Main")
}

tasks.test {
    useJUnitPlatform()
}
