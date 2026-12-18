/**
 * Precompiled [payguard.spring-service.gradle.kts][Payguard_spring_service_gradle] script plugin.
 *
 * @see Payguard_spring_service_gradle
 */
public
class Payguard_springServicePlugin : org.gradle.api.Plugin<org.gradle.api.Project> {
    override fun apply(target: org.gradle.api.Project) {
        try {
            Class
                .forName("Payguard_spring_service_gradle")
                .getDeclaredConstructor(org.gradle.api.Project::class.java, org.gradle.api.Project::class.java)
                .newInstance(target, target)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw e.targetException
        }
    }
}
