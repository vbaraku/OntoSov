package com.ontosov.services;

import it.unibz.inf.ontop.injection.OntopSQLOWLAPIConfiguration;
import it.unibz.inf.ontop.rdf4j.repository.OntopRepository;
import org.eclipse.rdf4j.query.TupleQuery;
import org.eclipse.rdf4j.query.TupleQueryResult;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.annotation.PreDestroy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

@Service
public class OntopService {
    private static final Logger log = LoggerFactory.getLogger(OntopService.class);
    private static final String ONTOP_DIR = "src/main/resources/ontop/controllers/";
    private static final int REQUEST_TIMEOUT_SECONDS = 30;
    private final ExecutorService executorService = Executors.newFixedThreadPool(10);

    /** Merged rows of a federation request, and the databases that could not be queried for it. */
    public record FederationResult(List<Map<String, String>> rows, Set<String> unavailable) {}

    // Cache for database configurations per controller (controllerId -> configs)
    private final ConcurrentHashMap<Long, Map<String, DatabaseConfig>> controllerConfigCache = new ConcurrentHashMap<>();

    // Cache for OBDA file paths per controller (controllerId -> list of OBDA paths)
    private final ConcurrentHashMap<Long, List<Path>> obdaFilesCache = new ConcurrentHashMap<>();

    // Cache for OntopRepository instances (cacheKey -> repository)
    // Key format: "controllerId_databaseName"
    private final ConcurrentHashMap<String, OntopRepository> repositoryCache = new ConcurrentHashMap<>();

    /**
     * Invalidates all caches for a specific controller.
     * Call this when database configs or OBDA mappings change.
     */
    public void invalidateControllerCache(Long controllerId) {
        log.info("Invalidating cache for controller: {}", controllerId);

        // Remove config cache
        controllerConfigCache.remove(controllerId);

        // Remove OBDA files cache
        obdaFilesCache.remove(controllerId);

        // Remove all repository caches for this controller
        String prefix = controllerId + "_";
        repositoryCache.entrySet().removeIf(entry -> {
            if (entry.getKey().startsWith(prefix)) {
                try {
                    entry.getValue().shutDown();
                } catch (Exception e) {
                    log.warn("Error shutting down cached repository: {}", e.getMessage());
                }
                return true;
            }
            return false;
        });
    }

    /**
     * Invalidates all caches. Use sparingly.
     */
    public void invalidateAllCaches() {
        log.info("Invalidating all caches");
        controllerConfigCache.clear();
        obdaFilesCache.clear();

        // Shutdown all cached repositories
        repositoryCache.forEach((key, repo) -> {
            try {
                repo.shutDown();
            } catch (Exception e) {
                log.warn("Error shutting down cached repository {}: {}", key, e.getMessage());
            }
        });
        repositoryCache.clear();
    }

    /**
     * Cleanup on service shutdown
     */
    @PreDestroy
    public void cleanup() {
        log.info("Shutting down OntopService, cleaning up cached repositories");
        invalidateAllCaches();
        executorService.shutdown();
    }

    private Map<String, DatabaseConfig> getDatabaseConfigs(Long controllerId) {
        return controllerConfigCache.computeIfAbsent(controllerId, id -> {
            log.info("Cache MISS for controller {} configs - loading from file", id);
            Properties properties = loadDatabaseProperties(id);
            return parseDatabaseConfigs(properties);
        });
    }

    private List<Path> getObdaFiles(Long controllerId) {
        return obdaFilesCache.computeIfAbsent(controllerId, id -> {
            log.info("Cache MISS for controller {} OBDA files - scanning directory", id);
            try {
                Path controllerDir = Paths.get(ONTOP_DIR, id.toString());
                if (!Files.isDirectory(controllerDir)) {
                    return Collections.emptyList();
                }
                return Files.list(controllerDir)
                        .filter(path -> path.toString().endsWith(".obda"))
                        .collect(Collectors.toList());
            } catch (Exception e) {
                log.error("Error listing OBDA files for controller: {}", id, e);
                return Collections.emptyList();
            }
        });
    }

    private OntopRepository getOrCreateRepository(String cacheKey, DatabaseConfig config, Path obdaPath) {
        return repositoryCache.computeIfAbsent(cacheKey, key -> {
            log.info("Cache MISS for repository {} - creating new instance", key);
            try {
                String mappingPath = obdaPath.toUri().toString();
                OntopSQLOWLAPIConfiguration ontopConfig = OntopSQLOWLAPIConfiguration.defaultBuilder()
                        .nativeOntopMappingFile(mappingPath)
                        .jdbcUrl(config.jdbcUrl)
                        .jdbcUser(config.username)
                        .jdbcPassword(config.password)
                        .enableTestMode()
                        .build();

                OntopRepository repository = OntopRepository.defaultRepository(ontopConfig);
                repository.init();  // Initialize the repository
                return repository;
            } catch (Exception e) {
                log.error("Error creating OntopRepository for {}: {}", key, e.getMessage());
                throw new RuntimeException("Failed to create OntopRepository", e);
            }
        });
    }

    private Properties loadDatabaseProperties(Long controllerId) {
        Properties properties = new Properties();
        Path propertiesPath = Paths.get(ONTOP_DIR, controllerId.toString(), "database_configs.properties");

        if (!Files.exists(propertiesPath)) {
            return properties; // controller has not registered a database yet
        }

        try {
            properties.load(Files.newBufferedReader(propertiesPath));
            log.info("Loaded {} properties", properties.size());
        } catch (Exception e) {
            log.error("Error loading database properties for controller: {}", controllerId, e);
            throw new RuntimeException("Error loading database properties for controller: " + controllerId, e);
        }

        return properties;
    }

    private Map<String, DatabaseConfig> parseDatabaseConfigs(Properties properties) {
        Map<String, DatabaseConfig> configs = new HashMap<>();

        Set<String> databaseIds = new HashSet<>();
        properties.stringPropertyNames().forEach(key -> {
            String[] parts = key.split("\\.");
            if (parts.length >= 2) {
                databaseIds.add(parts[1]);
            }
        });

        for (String dbId : databaseIds) {
            DatabaseConfig config = new DatabaseConfig();
            String prefix = "db." + dbId + ".";

            config.name = properties.getProperty(prefix + "name");
            config.type = properties.getProperty(prefix + "type");
            config.jdbcUrl = properties.getProperty(prefix + "jdbc.url").replace("\\:", ":");
            config.username = properties.getProperty(prefix + "jdbc.user");
            config.password = properties.getProperty(prefix + "jdbc.password");

            log.info("Parsed config for database {} -> Name: {}, Type: {}, URL: {}, User: {}",
                    dbId, config.name, config.type, config.jdbcUrl, config.username);

            configs.put(dbId, config);
        }

        return configs;
    }

    public List<Map<String, String>> executeQuery(Long controllerId, String taxId, String sparqlQuery) {
        return executeFederation(controllerId, taxId, sparqlQuery).rows();
    }

    /**
     * Runs the query on every database of the controller in parallel. The whole request shares one
     * deadline: a database that has not answered by then is cancelled and reported as unavailable,
     * as is one that fails.
     */
    public FederationResult executeFederation(Long controllerId, String taxId, String sparqlQuery) {
        Map<String, DatabaseConfig> dbConfigs = getDatabaseConfigs(controllerId);
        Map<String, Future<List<Map<String, String>>>> futures = new LinkedHashMap<>();
        List<Map<String, String>> rows = new ArrayList<>();
        Set<String> unavailable = new LinkedHashSet<>();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REQUEST_TIMEOUT_SECONDS);

        for (Path obdaPath : getObdaFiles(controllerId)) {
            String dbName = extractDatabaseName(obdaPath);
            DatabaseConfig dbConfig = findDatabaseConfig(dbConfigs, dbName);

            if (dbConfig == null) {
                log.warn("No configuration for mapping file {}", obdaPath);
                unavailable.add(dbName);
                continue;
            }
            futures.put(dbConfig.name, executorService.submit(() ->
                    queryDatabase(controllerId, dbConfig, obdaPath, sparqlQuery, taxId)));
        }

        for (Map.Entry<String, Future<List<Map<String, String>>>> entry : futures.entrySet()) {
            try {
                long remaining = Math.max(0, deadline - System.nanoTime());
                rows.addAll(entry.getValue().get(remaining, TimeUnit.NANOSECONDS));
            } catch (TimeoutException e) {
                entry.getValue().cancel(true);
                log.error("Database {} did not answer within the deadline", entry.getKey());
                unavailable.add(entry.getKey());
            } catch (Exception e) {
                log.error("Error executing query on database {}", entry.getKey(), e);
                unavailable.add(entry.getKey());
            }
        }

        return new FederationResult(rows, unavailable);
    }

    private List<Map<String, String>> queryDatabase(
            Long controllerId,
            DatabaseConfig config,
            Path obdaPath,
            String sparqlQuery,
            String taxId) {

        List<Map<String, String>> results = new ArrayList<>();
        String cacheKey = controllerId + "_" + config.name;

        try {
            OntopRepository repository = getOrCreateRepository(cacheKey, config, obdaPath);

            try (RepositoryConnection conn = repository.getConnection()) {
                String parameterizedQuery = sparqlQuery.replace("?taxIdParam", "\"" + taxId + "\"");

                log.info("Query: {}", parameterizedQuery);
                TupleQuery query = conn.prepareTupleQuery(parameterizedQuery);
                query.setMaxExecutionTime(REQUEST_TIMEOUT_SECONDS); // stops the SQL statement in the database

                try (TupleQueryResult rs = query.evaluate()) {
                    while (rs.hasNext()) {
                        var bindingSet = rs.next();

                        if (bindingSet.getValue("entity") == null ||
                                bindingSet.getValue("type") == null ||
                                bindingSet.getValue("parentEntity") == null ||
                                bindingSet.getValue("property") == null ||
                                bindingSet.getValue("value") == null) {
                            log.warn("Skipping result with null values: {}", bindingSet);
                            continue;
                        }

                        Map<String, String> resultRow = new HashMap<>();
                        resultRow.put("entity", bindingSet.getValue("entity").stringValue());
                        resultRow.put("type", bindingSet.getValue("type").stringValue());
                        resultRow.put("parentEntity", bindingSet.getValue("parentEntity").stringValue());
                        resultRow.put("property", bindingSet.getValue("property").stringValue());
                        resultRow.put("value", bindingSet.getValue("value").stringValue());
                        resultRow.put("source", config.name);
                        results.add(resultRow);
                        log.info("Result row: {}", resultRow);
                    }
                    log.info("Results: {}", results);
                }
            }
        } catch (Exception e) {
            log.error("Error querying database: {}", config.name, e);
            // Discard the failed repository and close its connections; the next call recreates it
            OntopRepository failed = repositoryCache.remove(cacheKey);
            if (failed != null) {
                failed.shutDown();
            }
            throw new RuntimeException("Query failed on database " + config.name, e);
        }

        return results;
    }

    private String extractDatabaseName(Path obdaPath) {
        String filename = obdaPath.getFileName().toString();
        return filename.substring(filename.indexOf("_") + 1, filename.lastIndexOf("_"));
    }

    private DatabaseConfig findDatabaseConfig(Map<String, DatabaseConfig> configs, String dbName) {
        return configs.values().stream()
                .filter(config -> config.name.equalsIgnoreCase(dbName))
                .findFirst()
                .orElse(null);
    }

    public String getPersonDataQuery() {
        return """
                PREFIX schema: <http://schema.org/>

                SELECT DISTINCT ?entity ?type ?parentEntity ?property ?value
                WHERE {
                    ?person a schema:Person ;
                            schema:taxID ?taxIdParam .
                    {
                        # Profile: the person's own attributes
                        ?person a ?type ;
                                ?property ?value .
                        BIND(?person AS ?entity)
                        BIND(?person AS ?parentEntity)
                        FILTER(!isIRI(?value))
                    }
                    UNION
                    {
                        # Records linked to the person, in either direction
                        { ?entity ?link ?person } UNION { ?person ?link ?entity }
                        ?entity a ?type ;
                                ?property ?value .
                        BIND(?entity AS ?parentEntity)
                        FILTER(!isIRI(?value) && ?type != schema:Person)
                    }
                    UNION
                    {
                        # Entities a record points to (the items of an order)
                        { ?parentEntity ?link ?person }
                        UNION { ?person ?link ?parentEntity }
                        ?parentEntity a ?parentType ;
                                      ?link2 ?entity .
                        ?entity a ?type ;
                                ?property ?value .
                        FILTER(!isIRI(?value) && ?type != schema:Person
                               && ?parentType != schema:Person)
                    }
                    UNION
                    {
                        # One step further (the product of an item)
                        { ?record ?link ?person } UNION { ?person ?link ?record }
                        ?record a ?recordType ;
                                ?link2 ?parentEntity .
                        ?parentEntity a ?parentType ;
                                      ?link3 ?entity .
                        ?entity a ?type ;
                                ?property ?value .
                        FILTER(!isIRI(?value) && ?type != schema:Person
                               && ?parentType != schema:Person
                               && ?recordType != schema:Person
                               && ?entity != ?record)
                    }
                }
                """;
    }

    private static class DatabaseConfig {
        String name;
        String type;
        String jdbcUrl;
        String username;
        String password;
    }
}