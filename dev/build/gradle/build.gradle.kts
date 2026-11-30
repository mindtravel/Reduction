plugins {
    `java-gradle-plugin`
}

group = "com.mindtravel.reduction"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

sourceSets {
    named("main") {
        java.setSrcDirs(listOf("src"))
    }
}

gradlePlugin {
    plugins {
        create("reductionBuildLogic") {
            id = "com.mindtravel.reduction.buildlogic"
            implementationClass = "com.mindtravel.reduction.buildlogic.ReductionBuildPlugin"
        }
    }
}
