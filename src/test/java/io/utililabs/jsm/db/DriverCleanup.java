package io.utililabs.jsm.db;

import java.sql.*;
import java.util.Enumeration;

/** Loaded in the driver's loader so caller-sensitive DriverManager enumeration can see its registrations. */
public final class DriverCleanup {
    public static void run() throws SQLException {
        ClassLoader owner=DriverCleanup.class.getClassLoader();
        Enumeration<Driver> drivers=DriverManager.getDrivers();
        while (drivers.hasMoreElements()) {
            Driver driver=drivers.nextElement();
            if (driver.getClass().getClassLoader()==owner) DriverManager.deregisterDriver(driver);
        }
    }
}
