package io.utililabs.jsm.db;

import io.utililabs.jsm.sql.Dialect;

import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** Environment variable names and user-supplied local drivers, never resolved secret values in reports. */
public final class ConnectionSettings {
    public final Dialect dialect;
    final String urlEnv,userEnv,passwordEnv;
    final List<Path> drivers;
    final JdbcTestLimits limits;

    public ConnectionSettings(Dialect dialect,String urlEnv,String userEnv,String passwordEnv,List<Path> drivers,JdbcTestLimits limits) {
        this.dialect=Objects.requireNonNull(dialect);
        this.urlEnv=envName(urlEnv);
        this.userEnv=envName(userEnv);
        this.passwordEnv=envName(passwordEnv);
        this.drivers=Collections.unmodifiableList(new ArrayList<>(drivers));
        this.limits=Objects.requireNonNull(limits);
    }
    private static String envName(String value) {
        if (value==null || !value.matches("[A-Za-z_][A-Za-z0-9_]*")) throw new IllegalArgumentException("Invalid DB environment variable name");
        return value;
    }

    String url() {
        String value=System.getenv(urlEnv);
        if (value==null || value.length()>2048) throw new IllegalArgumentException("Missing or invalid DB endpoint environment variable");
        String host="(?:[A-Za-z0-9][A-Za-z0-9.-]*|\\[[0-9A-Fa-f:]+\\])(?::[0-9]{1,5})?";
        String database="[A-Za-z0-9_.$-]+";
        String endpoint;
        switch (dialect) {
            case ORACLE: endpoint="jdbc:oracle:thin:@//"+host+"/"+database; break;
            case TIBERO: endpoint="jdbc:tibero:thin:@"+host+":"+database; break;
            case SQLSERVER: endpoint="jdbc:sqlserver://"+host+"(?:;databaseName="+database+")?(?:;encrypt=true)?;?"; break;
            default: endpoint="jdbc:"+dialect.id()+"://"+host+"/"+database;
        }
        if (!Pattern.matches(endpoint,value)) throw new IllegalArgumentException("Use a direct JDBC endpoint for the selected DB");
        return value;
    }
    Properties credentials() {
        Properties properties=new Properties();
        String user=System.getenv(userEnv),password=System.getenv(passwordEnv);
        if (user!=null) properties.setProperty("user",user);
        if (password!=null) properties.setProperty("password",password);
        String seconds=Integer.toString(limits.timeoutSeconds),ms=Long.toString(limits.timeoutSeconds*1000L);
        switch(dialect) {
            case POSTGRESQL: properties.setProperty("connectTimeout",seconds); properties.setProperty("socketTimeout",seconds); break;
            case MYSQL: case MARIADB: properties.setProperty("connectTimeout",ms); properties.setProperty("socketTimeout",ms); break;
            case SQLSERVER: properties.setProperty("loginTimeout",seconds); properties.setProperty("socketTimeout",ms); break;
            case ORACLE: properties.setProperty("oracle.net.CONNECT_TIMEOUT",ms); properties.setProperty("oracle.jdbc.ReadTimeout",ms); break;
            default: break;
        }
        return properties;
    }
    String driverClass() {
        switch(dialect) {
            case ORACLE: return "oracle.jdbc.OracleDriver";
            case POSTGRESQL: return "org.postgresql.Driver";
            case MYSQL: return "com.mysql.cj.jdbc.Driver";
            case MARIADB: return "org.mariadb.jdbc.Driver";
            case SQLSERVER: return "com.microsoft.sqlserver.jdbc.SQLServerDriver";
            case TIBERO: return "com.tmax.tibero.jdbc.TbDriver";
            default: throw new AssertionError(dialect);
        }
    }
}
