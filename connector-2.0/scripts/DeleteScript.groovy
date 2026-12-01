/* DeleteScript.groovy — ICF Delete. A 404 counts as deleted when deleteMissingTolerated is true (the default). */
import groovyx.net.http.Method

def cfg = Ea2.config(configuration)
def type = Ea2.type(objectClass)
String entityId = Ea2.checkId(uid?.uidValue)

def response = Ea2.send(Ea2.client(binding, configuration), Method.DELETE, Ea2.ENTITIES + '/' + Ea2.encode(entityId))
boolean absent = Ea2.raise(response, 'DELETE', cfg)
log.ok('{0}', "deleted ${type.name} '${entityId}'${absent ? ' (already absent)' : ''}".toString())
