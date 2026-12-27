package cn.jia.economy.team;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** No server URL, credentials or shared schema. Verify the private datadir before executing any DDL. */
abstract class TeamMySqlFixture {
    @TempDir static Path scratch;
    private static Process mysql;
    private static Path sockets;
    private static String url;

    @BeforeAll static void start() throws Exception {
        Path exe=Path.of(System.getenv("CYF_REVIEW_MYSQLD")).toRealPath();
        Path data=Files.createDirectory(scratch.resolve("data")).toRealPath();
        Path log=scratch.resolve("mysqld.log");
        String user="--user="+System.getProperty("user.name");
        String base="--basedir="+exe.getParent().getParent();
        var init=new ProcessBuilder(exe.toString(),"--no-defaults",user,base,"--initialize-insecure","--datadir="+data)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(init.waitFor(90,TimeUnit.SECONDS));
            assertEquals(0,init.exitValue());
        } finally { stop(init); }
        int port;
        do {
            try (var listener=new ServerSocket(0,0,InetAddress.getByName("127.0.0.1"))) { port=listener.getLocalPort(); }
        } while (Set.of(3306,10018,33060).contains(port));
        var root=System.getenv("CYF_REVIEW_MYSQL_SOCKET_DIR");
        sockets=Files.createTempDirectory(root==null ? scratch : Path.of(root),"tm-");
        mysql=new ProcessBuilder(exe.toString(),"--no-defaults",user,base,"--datadir="+data,"--port="+port,
                "--socket="+sockets.resolve("s"),"--pid-file="+scratch.resolve("server.pid"),"--bind-address=127.0.0.1",
                "--mysqlx=OFF","--skip-log-bin","--innodb-buffer-pool-size=67108864").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
        url="jdbc:mysql://127.0.0.1:"+port+"/";
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
        while (mysql.isAlive() && System.nanoTime()<end) {
            try (var c=source("mysql").getConnection(); var st=c.createStatement(); var rs=st.executeQuery("SELECT @@datadir")) {
                assertTrue(rs.next());
                assertEquals(data,Path.of(rs.getString(1)).toRealPath());
                return;
            } catch (SQLException starting) { Thread.sleep(100); }
        }
        fail("Owned MySQL not ready");
    }

    static JdbcTemplate database() {
        String name="money_"+UUID.randomUUID().toString().replace("-","");
        new JdbcTemplate(source("mysql")).execute("CREATE DATABASE "+name+" CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
        return new JdbcTemplate(source(name));
    }
    private static DriverManagerDataSource source(String name) {
        return new DriverManagerDataSource(url+name+"?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC&connectTimeout=2000","root","");
    }
    private static void stop(Process process) throws Exception {
        if (process!=null && process.isAlive()) {
            process.destroy();
            assertTrue(process.waitFor(60,TimeUnit.SECONDS));
        }
    }
    @AfterAll static void cleanup() throws Exception {
        stop(mysql);
        if (sockets!=null) {
            Files.deleteIfExists(sockets.resolve("s"));
            Files.deleteIfExists(sockets.resolve("s.lock"));
            Files.deleteIfExists(sockets);
        }
    }
}
