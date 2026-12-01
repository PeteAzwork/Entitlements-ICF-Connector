/*
 * Ea2.groovy — shared helpers for the barebones Connector 2.0 scripts (Connector 2.0 Design.md).
 *
 * Deployed as a Groovy source on the provisioner's classpath (connectors/entitlementsaccelerator/lib).
 * It holds what every script needs: the type read from the object class (§4), the HTTP call, the
 * HTTP → ICF error mapping, and the translation between ICF attributes and the service's documents.
 *
 * The connector has no configuration of its own. A type's entity kind and scope archetype come from its
 * nativeType in the provisioner's objectTypes ('subject:Customer'), which the scripts receive as the object class.
 * Its attributes are whatever IDM delivers. customConfiguration is optional and only overrides defaults.
 */
import groovy.json.JsonGenerator
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovyx.net.http.ContentType
import groovyx.net.http.Method
import groovyx.net.http.RESTClient
import org.apache.http.HttpRequest
import org.apache.http.HttpRequestInterceptor
import org.apache.http.client.HttpClient
import org.apache.http.client.config.RequestConfig
import org.apache.http.impl.client.HttpClientBuilder
import org.apache.http.protocol.HttpContext
import org.apache.http.ssl.SSLContexts
import org.identityconnectors.common.security.GuardedString
import org.identityconnectors.framework.common.exceptions.AlreadyExistsException
import org.identityconnectors.framework.common.exceptions.ConfigurationException
import org.identityconnectors.framework.common.exceptions.ConnectorException
import org.identityconnectors.framework.common.exceptions.ConnectorIOException
import org.identityconnectors.framework.common.exceptions.ConnectorSecurityException
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException
import org.identityconnectors.framework.common.exceptions.InvalidCredentialException
import org.identityconnectors.framework.common.exceptions.UnknownUidException
import org.identityconnectors.framework.common.objects.Attribute
import org.identityconnectors.framework.common.objects.AttributeBuilder
import org.identityconnectors.framework.common.objects.ConnectorObject
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder
import org.identityconnectors.framework.common.objects.Name
import org.identityconnectors.framework.common.objects.ObjectClass
import org.identityconnectors.framework.common.objects.Uid
import org.identityconnectors.framework.common.objects.filter.AndFilter
import org.identityconnectors.framework.common.objects.filter.AttributeFilter
import org.identityconnectors.framework.common.objects.filter.CompositeFilter
import org.identityconnectors.framework.common.objects.filter.ContainsFilter
import org.identityconnectors.framework.common.objects.filter.EqualsFilter
import org.identityconnectors.framework.common.objects.filter.Filter
import org.identityconnectors.framework.common.objects.filter.NotFilter
import org.identityconnectors.framework.common.objects.filter.OrFilter
import org.identityconnectors.framework.common.objects.filter.StartsWithFilter

class Ea2 {

    static final String ARCHETYPES = 'directArchetypes'
    static final String RELATIONSHIPS = 'entityRelationships'
    static final String LAST_EVALUATED = 'lastEvaluated'
    static final String ENTITIES = '/admin/entities'
    static final String SEARCH = '/admin/entities/search'
    static final int MAX_PAGE_SIZE = 1000

    static final Map<String, Integer> BASE_TYPES = [subject: 4, resource: 2]
    /** Attributes the connector manages itself; everything else IDM delivers is a domain attribute. */
    static final Set<String> MANAGED = [ARCHETYPES, RELATIONSHIPS, LAST_EVALUATED, '__UID__', '__NAME__'] as Set

    private static final JsonGenerator JSON = new JsonGenerator.Options().disableUnicodeEscaping().build()

    // ------------------------------------------------------------------ settings and types (§4)

    /** A property of the harness configuration, or null. Works for ScriptedRESTConfiguration and for an Expando. */
    static Object prop(Object target, String name) {
        if (target == null) return null
        if (target instanceof Expando) return (target as Expando).properties[name]
        target.hasProperty(name) != null ? target."$name" : null
    }

    /** The optional overrides: propertyBag, else customConfiguration parsed as ConfigSlurper text. Usually empty. */
    static Map bag(Object configuration) {
        Map bag = new LinkedHashMap((prop(configuration, 'propertyBag') ?: [:]) as Map)
        Object custom = prop(configuration, 'customConfiguration')
        if (bag.isEmpty() && custom?.toString()?.trim()) {
            bag.putAll(new ConfigSlurper().parse(custom.toString()).flatten())
        }
        bag
    }

    /** The settings, every one defaulted: serviceAddress, pageSize, byIdLookup, deleteMissingTolerated. */
    static Map config(Object configuration) {
        if (configuration == null) throw new ConfigurationException('The connector configuration is missing')
        Map bag = bag(configuration)
        String address = prop(configuration, 'serviceAddress')?.toString()?.trim()
        if (!address) throw new ConfigurationException('serviceAddress is required')
        String size = bag.pageSizeDefault?.toString()?.trim()
        if (size && !(size ==~ /\d+/)) throw new ConfigurationException("pageSizeDefault must be a whole number, not '${size}'")
        int pageSize = size ? size as int : 200
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) throw new ConfigurationException("pageSizeDefault must be from 1 to ${MAX_PAGE_SIZE}")
        String lookup = (bag.byIdLookup ?: 'get').toString().trim().toLowerCase()
        if (!(lookup in ['get', 'search'])) throw new ConfigurationException("byIdLookup '${lookup}' is not valid: use 'get' or 'search'")
        [serviceAddress        : address.replaceAll('/+$', ''),
         pageSize              : pageSize,
         byIdLookup            : lookup,
         deleteMissingTolerated: bag.deleteMissingTolerated == null || bag.deleteMissingTolerated.toString().trim().toLowerCase() != 'false']
    }

    /**
     * The type an object class names: 'subject' or 'resource', optionally followed by ':' and the type's scope
     * archetype, e.g. 'subject:Customer'. It is the nativeType of the type in the provisioner's objectTypes.
     * Returns [name, kind, baseType, scope]; scope is null when the object class names none.
     */
    static Map type(ObjectClass objectClass) {
        String value = objectClass?.objectClassValue?.trim() ?: ''
        int cut = value.indexOf(':')
        String kind = (cut < 0 ? value : value.substring(0, cut)).trim().toLowerCase()
        String scope = cut < 0 ? null : value.substring(cut + 1).trim()
        if (!BASE_TYPES.containsKey(kind) || (cut >= 0 && !scope)) {
            throw new ConnectorException("Object class '${value}' is not valid: a type's nativeType must be 'subject' or 'resource', " +
                "optionally followed by ':' and its scope archetype, such as 'subject:Customer'")
        }
        [name: value, kind: kind, baseType: BASE_TYPES[kind], scope: scope]
    }

    // ------------------------------------------------------------------ HTTP client

    /** The API key, held in the provisioner's encrypted password property. */
    static String apiKey(Object configuration) {
        Object password = prop(configuration, 'password')
        if (password instanceof GuardedString) {
            String value = null
            (password as GuardedString).access({ char[] chars -> value = new String(chars) } as GuardedString.Accessor)
            return value
        }
        password instanceof char[] ? new String(password as char[]) : password?.toString()
    }

    /** Customizer init: the API key header on every request, timeouts, the system trust store. */
    static void initClient(HttpClientBuilder builder, Object configuration) {
        Map bag = bag(configuration)
        String header = bag.apiKeyHeader?.toString() ?: 'X-API-KEY'
        String key = apiKey(configuration)
        if (!key) throw new ConfigurationException('The API key is required: put it in the password property')
        builder.addInterceptorFirst({ HttpRequest request, HttpContext context ->
            if (!request.containsHeader(header)) request.addHeader(header, key)
        } as HttpRequestInterceptor)
        int connect = bag.connectTimeoutMs ? bag.connectTimeoutMs.toString().trim() as int : 10_000
        int socket = bag.socketTimeoutMs ? bag.socketTimeoutMs.toString().trim() as int : 60_000
        builder.setDefaultRequestConfig(RequestConfig.custom()
            .setConnectTimeout(connect).setConnectionRequestTimeout(connect).setSocketTimeout(socket).build())
        builder.setSSLContext(SSLContexts.createSystemDefault())
    }

    /** Customizer decorate: the client the operation scripts use. A non-2xx status is returned, not thrown. */
    static RESTClient restClient(Object httpClient, Object configuration) {
        RESTClient client = new RESTClient(prop(configuration, 'serviceAddress')?.toString())
        if (httpClient instanceof HttpClient) {
            client.client = httpClient as HttpClient
        } else {
            client.headers[bag(configuration).apiKeyHeader?.toString() ?: 'X-API-KEY'] = apiKey(configuration)
        }
        client.handler.failure = client.handler.success
        client
    }

    /** The client for an operation script: customizedConnection if the harness bound one, else connection. */
    static Object client(Binding binding, Object configuration) {
        Object connection = binding.hasVariable('customizedConnection') && binding.getVariable('customizedConnection') != null ?
            binding.getVariable('customizedConnection') : (binding.hasVariable('connection') ? binding.getVariable('connection') : null)
        connection instanceof HttpClient ? restClient(connection, configuration) : connection
    }

    /** One call to the service. Returns [status, body (parsed JSON or null), raw]; a transport failure is retryable. */
    static Map send(Object client, Method method, String path, Object body = null) {
        String base = client.uri?.toString()?.replaceAll('/+$', '')
        if (!base) throw new ConfigurationException('The REST client has no base URI; check serviceAddress')
        Closure handler = { resp, data ->
            String raw = data == null ? null : (data instanceof Reader ? (data as Reader).text :
                data instanceof InputStream ? (data as InputStream).getText('UTF-8') : data.toString())
            Object json = null
            if (raw?.trim()) {
                try {
                    json = new JsonSlurper().parseText(raw)
                } catch (Exception ignored) {
                    json = null
                }
            }
            [status: resp.status as int, body: json, raw: raw]
        }
        try {
            client.request(new URI(base + path), method, ContentType.TEXT) {
                headers.Accept = 'application/json'
                if (body != null) {
                    requestContentType = ContentType.JSON
                    delegate.body = JsonOutput.toJson(body)
                }
                response.success = handler
                response.failure = handler
            } as Map
        } catch (IOException e) {
            throw new ConnectorIOException("The service could not be reached: ${e.class.simpleName}${e.message ? ': ' + e.message : ''}", e)
        }
    }

    /** URL-encodes an ID as one path segment. */
    static String encode(String id) {
        URLEncoder.encode(id, 'UTF-8').replace('+', '%20')
    }

    /**
     * Throws the ICF exception for a failed response. Returns true for a tolerated 404 (absent on GET or SEARCH,
     * already gone on DELETE when deleteMissingTolerated), false for success.
     */
    static boolean raise(Map response, String operation, Map config) {
        int status = response.status as int
        if (status >= 200 && status < 300) return false
        String body = response.raw?.toString()?.trim()
        String message = "HTTP ${status} during ${operation}" + (body ? ': ' + (body.length() > 500 ? body.substring(0, 500) + '…' : body) : '')
        if (status == 400) throw new InvalidAttributeValueException(message)
        if (status in [401, 403]) {
            if (operation == 'TEST') throw new InvalidCredentialException(message)
            throw new ConnectorSecurityException(message)
        }
        if (status == 404) {
            if (operation in ['GET', 'SEARCH']) return true
            if (operation == 'DELETE' && config.deleteMissingTolerated) return true
            if (operation in ['UPDATE', 'DELETE']) throw new UnknownUidException(message)
            throw new ConnectorException(message)
        }
        if (status == 409 && operation == 'CREATE') throw new AlreadyExistsException(message)
        if (status in [408, 429] || status >= 500) throw new ConnectorIOException(message)
        throw new ConnectorException(message)
    }

    // ------------------------------------------------------------------ write model

    /** Rejects a blank ID or one containing '/', which the service stores but cannot address by path. */
    static String checkId(String id) {
        if (id == null || !id.trim()) throw new InvalidAttributeValueException('The entity id is blank')
        if (id.contains('/')) throw new InvalidAttributeValueException("The entity id '${id}' contains '/', which the service cannot address by path")
        id
    }

    /**
     * The total write document from the ICF attributes: every delivered attribute (one without a value as ""),
     * attributes.ID, the scope archetype plus delivered archetypes, and the relationships parsed from
     * entityRelationships. The service keeps an attribute a write omits, so the mapping must deliver every
     * attribute on every write, as "" when it is empty in IDM (Design §6.3).
     */
    static Map payload(String id, Map type, Collection<Attribute> attributes) {
        checkId(id)
        Map<String, Attribute> byName = new LinkedHashMap<>()
        (attributes ?: []).each { Attribute a -> byName[a.name] = a }

        [Name.NAME, Uid.NAME].each { String identity ->
            Object value = values(byName[identity]).find { true }
            if (value != null && value.toString() != id) {
                throw new InvalidAttributeValueException("${type.name}: ${identity} '${value}' does not match the entity id '${id}'; they must be equal")
            }
        }
        if (byName.keySet().any { it in ['ID', 'id'] }) {
            throw new InvalidAttributeValueException("${type.name}: ID and id cannot be mapped as attributes; the connector sets them from the entity id")
        }

        Map<String, String> domain = new LinkedHashMap<>()
        domain.ID = id
        byName.keySet().findAll { !(it in MANAGED) }.each { String name ->
            List<Object> v = values(byName[name])
            if (v.size() > 1) throw new InvalidAttributeValueException("${type.name}: ${name} has ${v.size()} values, but the service's attributes are single-valued strings")
            domain[name] = v ? v[0].toString() : ''
        }

        LinkedHashSet<String> archetypes = new LinkedHashSet<>()
        if (type.scope) archetypes << (type.scope as String)
        values(byName[ARCHETYPES]).each { if (it.toString().trim()) archetypes << it.toString().trim() }

        List<Map> relationships = values(byName[RELATIONSHIPS]).collect { edge(it, id, type) }.unique()

        [id: id, baseType: type.baseType, attributes: domain, relationships: relationships, directArchetypes: new ArrayList<String>(archetypes)]
    }

    private static List<Object> values(Attribute a) {
        (a?.value ?: []).findAll { it != null }
    }

    /** One entityRelationships value as {sourceID, targetID, type}; it must name the entity as source or target. */
    private static Map edge(Object value, String id, Map type) {
        Object decoded
        try {
            decoded = new JsonSlurper().parseText(value.toString())
        } catch (Exception e) {
            decoded = null
        }
        Map m = decoded instanceof Map ? decoded as Map : null
        boolean ok = m != null && m.keySet() as Set == ['sourceID', 'targetID', 'type'] as Set &&
            m.values().every { it instanceof CharSequence && it.toString().trim() }
        if (!ok) {
            throw new InvalidAttributeValueException("${type.name} '${id}': ${RELATIONSHIPS} value '${value}' is not a relationship {\"sourceID\",\"targetID\",\"type\"}")
        }
        if (m.sourceID != id && m.targetID != id) {
            throw new InvalidAttributeValueException("${type.name} '${id}': ${RELATIONSHIPS} value '${value}' names neither end as '${id}'")
        }
        Map out = new LinkedHashMap()
        out.sourceID = m.sourceID.toString()
        out.targetID = m.targetID.toString()
        out.type = m.type.toString()
        out
    }

    // ------------------------------------------------------------------ read models

    /** A number as is; "Subject"/"Resource" or a numeric string mapped to a number; anything else null. */
    static Integer baseTypeOf(Object raw) {
        if (raw instanceof Number) return (raw as Number).intValue()
        String s = raw?.toString()?.trim()
        if (!s) return null
        if (s ==~ /\d+/) return s as Integer
        BASE_TYPES[s.toLowerCase()]
    }

    /** The read model (GET): relationships known, archetypes unknown. Null when the document has no id. */
    static Map fromEntity(Map entity) {
        if (!(entity?.id instanceof CharSequence) || !entity.id.toString().trim()) return null
        Object attrs = entity.containsKey('Attributes') ? entity.Attributes : entity.attributes
        Map<String, String> attributes = new LinkedHashMap<>()
        if (attrs instanceof Map) {
            (attrs as Map).each { k, v ->
                Object value = v instanceof Map ? (v as Map).value : v
                if (k != 'ID' && value != null) attributes[k as String] = value.toString()
            }
        }
        List<String> edges = (entity.relationships instanceof Collection ? entity.relationships as Collection : [])
            .findAll { it instanceof Map && it.source && it.target && it.type }
            .collect { edgeString(it.source.toString(), it.target.toString(), it.type.toString()) }.unique().sort()
        [id: entity.id.toString(), baseType: baseTypeOf(entity.baseType), attributes: attributes, edges: edges,
         archetypes: null, lastEvaluated: entity.lastEvaluated?.toString()]
    }

    /** A search item: archetypes known (isArchetypes), relationships unknown. Null when it has no uid or name. */
    static Map fromSearchItem(Map item) {
        Object id = item?.uid instanceof CharSequence && item.uid.toString().trim() ? item.uid : item?.name
        if (!(id instanceof CharSequence) || !id.toString().trim()) return null
        Map<String, String> attributes = new LinkedHashMap<>()
        if (item.attributes instanceof Map) {
            (item.attributes as Map).each { k, v -> if (k != 'ID' && v != null) attributes[k as String] = v.toString() }
        }
        List<String> archetypes = new ArrayList<String>(new LinkedHashSet<String>(
            [item.isArchetypes, item.directArchetypes].findAll { it instanceof Collection }.flatten().findAll { it != null }.collect { it.toString() }))
        [id: id.toString(), baseType: baseTypeOf(item.baseType), attributes: attributes, edges: null,
         archetypes: archetypes, lastEvaluated: item.lastEvaluated?.toString()]
    }

    /** The canonical entityRelationships value: keys in this order, no whitespace. */
    static String edgeString(String source, String target, String type) {
        Map m = new LinkedHashMap()
        m.sourceID = source
        m.targetID = target
        m.type = type
        JSON.toJson(m)
    }

    /** The results of a search response. */
    static List<Map> items(Map response) {
        Object results = response.body instanceof Map ? (response.body as Map).results : null
        results instanceof Collection ? (results as Collection).findAll { it instanceof Map } as List<Map> : []
    }

    /** True when the document carries the type's scope archetype, or the type has none. */
    static boolean inScope(Map doc, Map type) {
        type.scope == null || type.scope in (doc.archetypes ?: [])
    }

    /**
     * A document as an ICF object, with every attribute the service holds; IDM keeps the ones its objectTypes
     * declares. An attribute stored as "" is absent, because that is how one is cleared.
     */
    static ConnectorObject decode(Map doc, Map type, ObjectClass objectClass) {
        ConnectorObjectBuilder b = new ConnectorObjectBuilder().setObjectClass(objectClass).setUid(doc.id as String).setName(doc.id as String)
        ((doc.attributes ?: [:]) as Map<String, String>).each { String name, String value ->
            if (value != null && value != '' && !(name in MANAGED)) b.addAttribute(AttributeBuilder.build(name, value))
        }
        if (doc.archetypes != null) b.addAttribute(AttributeBuilder.build(ARCHETYPES, new ArrayList<Object>(doc.archetypes as List)))
        if (doc.edges != null) b.addAttribute(AttributeBuilder.build(RELATIONSHIPS, new ArrayList<Object>(doc.edges as List)))
        if (doc.lastEvaluated != null) b.addAttribute(AttributeBuilder.build(LAST_EVALUATED, doc.lastEvaluated as String))
        b.build()
    }

    // ------------------------------------------------------------------ search filters

    /** The ID of a top-level equals on __UID__ or __NAME__, which is a read by ID; null for any other filter. */
    static String idOf(Filter filter) {
        if (!(filter instanceof EqualsFilter)) return null
        Attribute a = (filter as EqualsFilter).attribute
        if (!(a.name in [Uid.NAME, Name.NAME])) return null
        Object value = values(a).find { true }
        if (value == null || !value.toString()) throw new UnsupportedOperationException('Search filter: a read by ID needs a non-empty value')
        value.toString()
    }

    /** The service's filter tree. Anything it cannot express is refused, never widened to a full enumeration. */
    static Map translate(Filter filter, Map type) {
        if (filter instanceof AndFilter || filter instanceof OrFilter) {
            String op = filter instanceof AndFilter ? 'AND' : 'OR'
            return new ArrayList<Filter>((filter as CompositeFilter).filters).collect { translate(it, type) }
                .inject { Map left, Map right -> [operation: op, left: left, right: right] } as Map
        }
        if (filter instanceof NotFilter) {
            Map inner = new LinkedHashMap(translate((filter as NotFilter).filter, type))
            inner.not = !(inner.not == true)
            return inner
        }
        String op = filter instanceof EqualsFilter ? 'EQUALS' : filter instanceof ContainsFilter ? 'CONTAINS' :
            filter instanceof StartsWithFilter ? 'STARTSWITH' : null
        if (op == null) throw new UnsupportedOperationException("Search filter ${filter.class.simpleName} is not supported: use equals, contains or starts-with, combined with and, or and not")
        Attribute a = (filter as AttributeFilter).attribute
        List<Object> v = values(a)
        if (a.name in MANAGED || v.size() != 1) {
            throw new UnsupportedOperationException("Search filter on ${a.name} is not supported: filter on one value of a domain attribute")
        }
        [operation: op, left: a.name, right: v[0].toString()]
    }
}
