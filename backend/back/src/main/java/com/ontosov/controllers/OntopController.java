package com.ontosov.controllers;

import com.ontosov.services.OntopService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/ontop")
public class OntopController {

    private static final Logger log = LoggerFactory.getLogger(OntopController.class);
    private static final String SCHEMA = "http://schema.org/";
    private static final String PERSON = SCHEMA + "Person";
    private static final int MAX_NESTING = 2; // the query goes two steps beyond a first-level record

    @Autowired
    private OntopService ontopService;

    /**
     * Returns {"sources": {database: {...}}, "unavailable": [database, ...]}. Databases that failed or
     * did not answer in time are named, so that a missing source is not mistaken for an empty one.
     */
    @GetMapping("/person/{taxId}/controller/{controllerId}")
    public ResponseEntity<Map<String, Object>> getPersonData(
            @PathVariable String taxId,
            @PathVariable Long controllerId) {
        try {
            OntopService.FederationResult result =
                    ontopService.executeFederation(controllerId, taxId, ontopService.getPersonDataQuery());

            Map<String, Object> sources = new LinkedHashMap<>();
            result.rows().stream()
                    .collect(Collectors.groupingBy(row -> row.get("source"), LinkedHashMap::new, Collectors.toList()))
                    .forEach((source, rows) -> sources.put(source, buildSource(rows)));

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("sources", sources);
            response.put("unavailable", result.unavailable());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("Error assembling the federation view of controller {}", controllerId, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /** Turns the flat rows of one database into profile attributes and records with their nested entities. */
    static Map<String, Object> buildSource(List<Map<String, String>> rows) {
        Map<String, Object> person = new LinkedHashMap<>();
        Map<String, Map<String, Object>> records = new LinkedHashMap<>();
        Map<String, Map<String, Map<String, Object>>> children = new LinkedHashMap<>(); // parent -> its entities

        for (Map<String, String> row : rows) {
            String entity = row.get("entity");
            String parent = row.get("parentEntity");
            String property = localName(row.get("property"));

            if (PERSON.equals(row.get("type"))) {
                person.put(property, row.get("value"));
                continue;
            }
            Map<String, Map<String, Object>> level = entity.equals(parent)
                    ? records
                    : children.computeIfAbsent(parent, k -> new LinkedHashMap<>());
            Map<String, Object> node = level.computeIfAbsent(entity, k -> newNode(entity, localName(row.get("type"))));
            propertiesOf(node).put(property, row.get("value"));
        }

        // A parent without attributes of its own has no rows: list its entities as records themselves
        Set<String> known = new HashSet<>(records.keySet());
        children.values().forEach(level -> known.addAll(level.keySet()));
        children.forEach((parent, level) -> {
            if (!known.contains(parent)) {
                level.forEach(records::putIfAbsent);
            }
        });

        Map<String, Object> source = new LinkedHashMap<>();
        if (!person.isEmpty()) {
            source.put("Person", person);
        }
        records.values().stream()
                .map(record -> withNested(record, children, MAX_NESTING))
                .collect(Collectors.groupingBy(r -> (String) r.get("type"), LinkedHashMap::new, Collectors.toList()))
                .forEach(source::put);
        return source;
    }

    private static Map<String, Object> newNode(String entity, String type) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("entityId", entity);
        node.put("type", type);
        node.put("properties", new LinkedHashMap<String, String>());
        return node;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> propertiesOf(Map<String, Object> node) {
        return (Map<String, String>) node.get("properties");
    }

    private static Map<String, Object> withNested(
            Map<String, Object> node, Map<String, Map<String, Map<String, Object>>> children, int depth) {
        Map<String, Object> copy = new LinkedHashMap<>(node);
        List<Map<String, Object>> nested = new ArrayList<>();
        if (depth > 0) {
            children.getOrDefault((String) node.get("entityId"), Map.of()).values()
                    .forEach(child -> nested.add(withNested(child, children, depth - 1)));
        }
        copy.put("nested", nested);
        return copy;
    }

    private static String localName(String iri) {
        return iri.startsWith(SCHEMA) ? iri.substring(SCHEMA.length()) : iri;
    }
}
