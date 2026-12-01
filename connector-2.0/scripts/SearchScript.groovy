/*
 * SearchScript.groovy — ICF Search and Get.
 *   - equals on __UID__ or __NAME__: a read by ID. GET /admin/entities/{id} (relationships, no archetypes), or with
 *     byIdLookup='search' a search on the ID (archetypes, no relationships). Checks the base type only.
 *   - any other filter, or none: POST /admin/entities/search for the type's base type, keeping entities that
 *     carry the type's scope archetype. One page when IDM sets a page size, otherwise every page.
 * Returns the SearchResult, whose cookie is the service's own paging cookie.
 */
import groovyx.net.http.Method
import org.identityconnectors.framework.common.exceptions.ConnectorIOException
import org.identityconnectors.framework.common.objects.ConnectorObject
import org.identityconnectors.framework.common.objects.ResultsHandler
import org.identityconnectors.framework.common.objects.SearchResult

def cfg = Ea2.config(configuration)
def type = Ea2.type(objectClass)
def client = Ea2.client(binding, configuration)
def resultHandler = handler
def scriptLog = log
def deliver = { ConnectorObject object ->
    (resultHandler instanceof ResultsHandler ? resultHandler.handle(object) : resultHandler.call(object)) != Boolean.FALSE
}

// ---- read by ID
String entityId = Ea2.idOf(filter)
if (entityId != null) {
    Map doc = null
    if (cfg.byIdLookup == 'search') {
        def response = Ea2.send(client, Method.POST, Ea2.SEARCH,
            [objectClass: type.baseType, filter: [operation: 'EQUALS', left: 'ID', right: entityId], pageSize: cfg.pageSize])
        if (!Ea2.raise(response, 'SEARCH', cfg)) doc = Ea2.items(response).collect { Ea2.fromSearchItem(it) }.find { it?.id == entityId }
    } else {
        def response = Ea2.send(client, Method.GET, Ea2.ENTITIES + '/' + Ea2.encode(entityId))
        if (!Ea2.raise(response, 'GET', cfg)) {
            doc = response.body instanceof Map ? Ea2.fromEntity(response.body) : null
            if (doc == null) throw new ConnectorIOException("GET of ${type.name} '${entityId}' returned HTTP ${response.status} without an entity")
        }
    }
    if (doc != null && doc.baseType == type.baseType) deliver(Ea2.decode(doc, type, objectClass))
    return new SearchResult()
}

// ---- enumeration
Map tree = filter == null ? null : Ea2.translate(filter, type)
Integer callerPageSize = options?.pageSize != null && options.pageSize > 0 ? options.pageSize : null
int pageSize = callerPageSize != null ? Math.min(callerPageSize, Ea2.MAX_PAGE_SIZE) : cfg.pageSize
String cookie = options?.pagedResultsCookie ?: null

while (true) {
    Map query = [objectClass: type.baseType, pageSize: pageSize]
    if (tree != null) query.filter = tree
    if (cookie) query.pagedResultsCookie = cookie
    def response = Ea2.send(client, Method.POST, Ea2.SEARCH, query)
    if (Ea2.raise(response, 'SEARCH', cfg)) return new SearchResult()

    List<Map> items = Ea2.items(response)
    Set<String> delivered = new HashSet<String>()   // the service can repeat an item within a page
    boolean more = true
    for (Map item : items) {
        Map doc = Ea2.fromSearchItem(item)
        if (doc == null) {
            scriptLog.warn('{0}', 'skipped a search result with no uid or name')
            continue
        }
        if (doc.baseType != type.baseType || !Ea2.inScope(doc, type) || !delivered.add(doc.id)) continue
        if (!deliver(Ea2.decode(doc, type, objectClass))) {
            more = false
            break
        }
    }

    Map body = response.body instanceof Map ? response.body : [:]
    String next = body.hasMore == false || items.isEmpty() ? null : body.pagedResultsCookie?.toString()
    if (callerPageSize != null) return new SearchResult(next ?: null, -1)
    if (!more || !next || next == cookie) return new SearchResult()
    cookie = next
}
