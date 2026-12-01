/*
 * UpdateScript.groovy — ICF Update: PUT the total document. Never reads the entity first.
 * Refuses value deltas, and any update without entityRelationships or directArchetypes: the service replaces
 * both in full, so a PUT without them would delete them (Connector 2.0 Design.md §7.1).
 */
import groovyx.net.http.Method
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException

if (binding.hasVariable('operation') && binding.getVariable('operation')?.toString() in ['ADD_ATTRIBUTE_VALUES', 'REMOVE_ATTRIBUTE_VALUES']) {
    throw new UnsupportedOperationException("${binding.getVariable('operation')} is not supported: the service takes the full state on every update")
}
def cfg = Ea2.config(configuration)
def type = Ea2.type(objectClass)
if (uid?.uidValue == null) throw new InvalidAttributeValueException("${type.name}: an update needs a Uid")
String entityId = uid.uidValue

def names = (attributes ?: [])*.name as Set
[Ea2.RELATIONSHIPS, Ea2.ARCHETYPES].each { String required ->
    if (!(required in names)) {
        throw new InvalidAttributeValueException("${type.name} '${entityId}': the update omits ${required}. The service replaces it in full on every update, so map it, empty if there are none")
    }
}

def response = Ea2.send(Ea2.client(binding, configuration), Method.PUT, Ea2.ENTITIES + '/' + Ea2.encode(Ea2.checkId(entityId)), Ea2.payload(entityId, type, attributes))
Ea2.raise(response, 'UPDATE', cfg)
log.ok('{0}', "updated ${type.name} '${entityId}'".toString())
return uid
