val simulatorBinary = providers.gradleProperty("grblhalSimulator")
    .orElse(providers.environmentVariable("GRBLHAL_SIMULATOR"))

tasks.named<Test>("simulatorTest") {
    // The external process and fresh EEPROM are part of every requested run.
    outputs.upToDateWhen { false }
    doFirst {
        check(System.getProperty("os.name").startsWith("Linux")) { "Simulator tests require Linux" }
        val binary = simulatorBinary.orNull?.let { file(it) }
        check(binary != null && binary.isFile && binary.canExecute()) {
            "Build with bash scripts/build-grblhal-simulator.sh and set GRBLHAL_SIMULATOR or -PgrblhalSimulator"
        }
        systemProperty("grblhal.simulator", binary.absolutePath)
    }
}
