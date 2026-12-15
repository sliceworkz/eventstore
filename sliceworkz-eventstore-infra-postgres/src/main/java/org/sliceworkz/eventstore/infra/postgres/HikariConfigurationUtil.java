/*
 * Sliceworkz Eventstore - a Java/Postgres DCB Eventstore implementation
 * Copyright © 2025-2026 Sliceworkz / XTi (info@sliceworkz.org)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.sliceworkz.eventstore.infra.postgres;

import java.lang.reflect.Method;
import java.util.Properties;

import org.sliceworkz.eventstore.spi.EventStorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.zaxxer.hikari.HikariConfig;

/*
 * Example config file (pooled and non-pooled configuration, as LISTEN/NOTIFY doesnt work with pgbouncer).
 * Keys under 'datasource.' go to the PostgreSQL JDBC driver as they are, and it ignores a name it does not know
 * without a word -- so only pgjdbc's own names belong there (its prepared-statement knobs are 'prepareThreshold',
 * 'preparedStatementCacheQueries' and 'preparedStatementCacheSizeMiB'; the defaults need no setting):

db.pooled.url=jdbc:postgresql://host-pooler.domain.com/db
db.pooled.username=username
db.pooled.password=password
db.pooled.leakDetectionThreshold=2000
db.pooled.maximumPoolSize=25
db.pooled.datasource.sslmode=require
db.pooled.datasource.channelBinding=require

db.nonpooled.url=jdbc:postgresql://host.domain.com/db
db.nonpooled.username=username
db.nonpooled.password=password
db.nonpooled.leakDetectionThreshold=60000
db.nonpooled.maximumPoolSize=2
db.nonpooled.datasource.sslmode=require
db.nonpooled.datasource.channelBinding=require

 */
public class HikariConfigurationUtil {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(HikariConfigurationUtil.class);
    
    /**
     * Creates and populates a HikariConfig from the section of the properties named by {@code connectionName}.
     * <p>
     * <strong>A section is present when any key belongs to it</strong> — a HikariCP property
     * ({@code db.pooled.url}) as much as a driver property ({@code db.pooled.datasource.sslmode}). A
     * section of HikariCP properties alone is the ordinary one; reading it as absent would fail
     * {@code build()} for a {@code pooled} section, and for a {@code nonpooled} section would put the
     * LISTEN/NOTIFY monitors on the pooled connections without a word, which behind a transaction pooler is
     * exactly what the separate section is there to prevent.
     * <p>
     * A key belongs to the section when what follows the prefix is a single name (a HikariCP property) or
     * starts with {@code datasource.}. For the unnamed section ({@code db.*}) a longer remainder is a key of
     * a named section ({@code db.pooled.url}) and is left alone; within a named section it is logged and
     * ignored, as an unknown HikariCP property is.
     * <p>
     * A section that is present must say where the database is, through {@code url} (or a HikariCP
     * {@code dataSourceClassName}); one that does not is refused here, naming the section, rather than by
     * HikariCP when the pool is created.
     *
     * @param connectionName the name of the section (e.g., "pooled", "nonpooled"); null for the unnamed {@code db.*} section
     * @param props the Properties object containing configuration
     * @return the configuration of the section, or null when no key belongs to it
     * @throws EventStorageException when the section is present and names no database
     */
    public static HikariConfig createConfig(String connectionName, Properties props) {
        HikariConfig config = new HikariConfig();
        String prefix = "db." + (connectionName==null?"":(connectionName + "."));
        String datasourcePrefix = prefix + "datasource.";

        LOGGER.info("loading db properties with prefix '{}'", prefix);

        boolean propertiesFound = false;

        for (String key : props.stringPropertyNames()) {
            if (!key.startsWith(prefix)) {
                continue;
            }

            String value = props.getProperty(key);

            if (key.startsWith(datasourcePrefix)) {
                // a property for the JDBC driver
                config.addDataSourceProperty(key.substring(datasourcePrefix.length()), value);
                propertiesFound = true;
            } else {
                String propertyName = key.substring(prefix.length());
                if (propertyName.contains(".")) {
                    if (connectionName != null) {
                        LOGGER.warn("ignoring db property '{}': not a HikariCP property and not under '{}'", key, datasourcePrefix);
                    }
                    // in the unnamed section, a key of a named one
                    continue;
                }
                // a HikariCP property
                setHikariProperty(config, propertyName, value);
                propertiesFound = true;
            }
        }

        if ( !propertiesFound ) {
            LOGGER.info("no configuration found in db properties with prefix '{}'", prefix);
            return null;
        }
        if ( config.getJdbcUrl() == null && config.getDataSourceClassName() == null ) {
            throw new EventStorageException("database configuration section '%s' names no database: set '%surl'".formatted(prefix, prefix));
        }
        return config;
    }

    /**
     * Sets a property on HikariConfig using reflection to find the appropriate setter.
     * <p>
     * <strong>The value never appears in the exception message.</strong> Every non-{@code datasource.}
     * key of the db properties reaches this method, and {@code db.<name>.password} is one of them (see
     * the example configuration above), so interpolating the value would put a database password into
     * an exception message and from there into logs, stack traces and error reporters. The property
     * name is what makes such a failure actionable and is kept; the type the setter expected is kept
     * too, since the realistic failures are a numeric property fed a non-numeric value and a Hikari
     * setter rejecting one. The detail is left to the cause.
     */
    static void setHikariProperty(HikariConfig config, String propertyName, String value) {
        if (propertyName == null || propertyName.isEmpty()) {
            // a db properties line that is nothing but its prefix, e.g. "db.pooled.=x"
            throw new IllegalArgumentException("Cannot set a HikariCP property with an empty name: the db properties hold a key consisting of nothing but its 'db.<name>.' prefix");
        }

        // Convert property name to setter method name (e.g., "url" -> "setJdbcUrl", "username" -> "setUsername")
        String methodName = "set" + Character.toUpperCase(propertyName.charAt(0)) + propertyName.substring(1);

        // Special case: "url" maps to "setJdbcUrl"
        if ("url".equals(propertyName)) {
            methodName = "setJdbcUrl";
        }

        Class<?> expectedType = null;
        try {
            // Try to find the setter method with String parameter
            Method method = findSetterMethod(config.getClass(), methodName);

            if (method != null) {
                expectedType = method.getParameterTypes()[0];
                Object convertedValue = convertValue(value, expectedType);
                method.invoke(config, convertedValue);
            } else {
                LOGGER.warn("No setter found for property: {}", propertyName);
            }
        } catch (Exception e) {
            throw new RuntimeException("Error setting property '%s'%s -- the value is omitted because db properties can hold secrets"
                    .formatted(propertyName, expectedType == null ? "" : " (expected %s)".formatted(expectedType.getSimpleName())), e);
        }
    }
    
    /**
     * Finds a setter method by name, looking for String, long, or int parameter types
     */
    private static Method findSetterMethod(Class<?> clazz, String methodName) {
        // Try String parameter first
        try {
            return clazz.getMethod(methodName, String.class);
        } catch (NoSuchMethodException e) {
            // Continue to try other types
        }
        
        // Try long parameter
        try {
            return clazz.getMethod(methodName, long.class);
        } catch (NoSuchMethodException e) {
            // Continue to try other types
        }
        
        // Try int parameter
        try {
            return clazz.getMethod(methodName, int.class);
        } catch (NoSuchMethodException e) {
            // Continue to try other types
        }
        
        // Try boolean parameter
        try {
            return clazz.getMethod(methodName, boolean.class);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }
    
    /**
     * Converts string value to appropriate type
     */
    private static Object convertValue(String value, Class<?> targetType) {
        if (targetType == String.class) {
            return value;
        } else if (targetType == long.class || targetType == Long.class) {
            return Long.parseLong(value);
        } else if (targetType == int.class || targetType == Integer.class) {
            return Integer.parseInt(value);
        } else if (targetType == boolean.class || targetType == Boolean.class) {
            return Boolean.parseBoolean(value);
        }
        return value;
    }
    
}