import app.kumo.desktop.AppDirs
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals

class AppDirsTest {
    @Test
    fun `data folder is owner-only where POSIX permissions exist`() {
        val dir = TestDirs.create("kumo-appdirs")
        if (Files.getFileStore(dir.toPath()).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwxrwxr-x"))
            with(AppDirs) { dir.ownerOnly() }
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.toPath())))
        } else {
            // Windows / FAT: nothing to set, and nothing must throw.
            with(AppDirs) { dir.ownerOnly() }
        }
    }
}
