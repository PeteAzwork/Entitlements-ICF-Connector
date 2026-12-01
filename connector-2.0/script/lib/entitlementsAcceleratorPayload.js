/*
 * entitlementsAcceleratorPayload.js — mapping-side payload library, Connector 2.0 (Connector 2.0 Design.md §5).
 *
 * Deployed to <idm>/script/lib/entitlementsAcceleratorPayload.js and used from mapping property transforms:
 *   var lib = require('lib/entitlementsAcceleratorPayload');
 *
 * Everything it needs is passed in by the mapping. It reads no provisioner or managed configuration.
 * Runs in IDM's Rhino engine: ES5 only; the only globals are `openidm` and `logger`.
 */
(function (exports) {
    'use strict';

    function log(level, message) {
        if (typeof logger !== 'undefined' && logger && typeof logger[level] === 'function') {
            logger[level]('entitlementsAcceleratorPayload: ' + message);
        }
    }

    function blank(value) {
        return value === null || value === undefined || String(value) === '';
    }

    /** openidm.read returns wrapped Java lists, for which Array.isArray is false, so lists are read by index. */
    function isList(value) {
        return Array.isArray(value) ||
            (value !== null && typeof value === 'object' && typeof value.length === 'number' && value._ref === undefined);
    }

    function toArray(value) {
        var out = [];
        var i;
        for (i = 0; i < value.length; i++) {
            out.push(value[i]);
        }
        return out;
    }

    /** The references held by a relationship property: one {_ref} object or a list of them. */
    function referencesOf(value) {
        if (value === null || value === undefined) {
            return [];
        }
        return (isList(value) ? toArray(value) : [value]).filter(function (ref) {
            return ref && typeof ref === 'object' && ref._ref;
        });
    }

    /** The managed resource and path of a reference; some IDM versions return only _ref. */
    function target(ref) {
        var path = String(ref._ref);
        return { collection: ref._refResourceCollection || path.substring(0, path.lastIndexOf('/')), path: path };
    }

    function edge(sourceId, targetId, type) {
        return '{"sourceID":' + JSON.stringify(String(sourceId)) + ',"targetID":' + JSON.stringify(String(targetId)) +
            ',"type":' + JSON.stringify(String(type)) + '}';
    }

    /** [remoteType, direction] for one property of the model; throws when it is malformed. */
    function declared(model, property) {
        var entry = model.relationships[property];
        var type = entry && entry[0];
        var direction = entry && entry[1] ? String(entry[1]).toLowerCase() : null;
        if (blank(type) || (direction !== 'outbound' && direction !== 'inbound')) {
            throw new Error("Relationship '" + property + "' must be [remoteType, 'outbound' | 'inbound']");
        }
        return { type: String(type), outbound: direction === 'outbound' };
    }

    /**
     * The complete edge set of one managed object, as canonical JSON strings (sorted, no duplicates):
     *   {"sourceID":<source remote id>,"targetID":<target remote id>,"type":<remoteType>}
     *
     *   lib.buildRelationships('managed/user', source._id, {
     *       ids: { 'managed/user': 'userName', 'managed/account': 'accountId' },
     *       relationships: { owns: ['Owns', 'outbound'], manager: ['ReportsTo', 'outbound'], reports: ['ReportsTo', 'inbound'] }
     *   });
     *
     * @param resource  the mapping's source resource, e.g. 'managed/user'
     * @param sourceId  the IDM _id of the object being synchronised
     * @param model     ids: the ID property of every managed resource involved, by resource path;
     *                  relationships: [remoteType, direction] per IDM relationship property to synchronise.
     *                  'outbound' means this object is the relationship's source; 'inbound', its target.
     * Properties not listed are ignored. A reference to a resource missing from ids, to a deleted object, or to an
     * object without its ID property is skipped with a warning.
     */
    exports.buildRelationships = function (resource, sourceId, model) {
        var ids = (model && model.ids) || {};
        var relationships = (model && model.relationships) || {};
        if (blank(ids[resource])) {
            throw new Error("buildRelationships: ids has no ID property for '" + resource + "'");
        }
        var sourcePath = resource + '/' + sourceId;
        var properties = Object.keys(relationships).sort();
        if (properties.length === 0) {
            return [];
        }
        var source = openidm.read(sourcePath, null, ['*', '*_ref']);
        if (!source) {
            throw new Error('buildRelationships: ' + sourcePath + ' does not exist');
        }
        var me = source[ids[resource]];
        if (blank(me)) {
            throw new Error('buildRelationships: ' + sourcePath + ' has no ' + ids[resource] + ', its remote ID');
        }

        var related = {};   // remote IDs of related objects, by path; null when one cannot be resolved
        var seen = {};
        var edges = [];
        properties.forEach(function (property) {
            var spec = declared(model, property);
            referencesOf(source[property]).forEach(function (ref) {
                var t = target(ref);
                var idProperty = ids[t.collection];
                if (blank(idProperty)) {
                    log('warn', 'skipping ' + t.path + " in '" + property + "' of " + sourcePath + ': ids has no ID property for ' + t.collection);
                    return;
                }
                if (!Object.prototype.hasOwnProperty.call(related, t.path)) {
                    var object = openidm.read(t.path, null, [idProperty]);
                    if (!object || blank(object[idProperty])) {
                        log('warn', 'skipping ' + t.path + " in '" + property + "' of " + sourcePath + ': ' +
                            (object ? 'it has no ' + idProperty + ', its remote ID' : 'the object does not exist'));
                        related[t.path] = null;
                    } else {
                        related[t.path] = String(object[idProperty]);
                    }
                }
                var other = related[t.path];
                if (other === null) {
                    return;
                }
                var text = spec.outbound ? edge(me, other, spec.type) : edge(other, me, spec.type);
                if (!seen[text]) {
                    seen[text] = true;
                    edges.push(text);
                }
            });
        });
        return edges.sort();
    };

    /**
     * Dynamic archetypes from an IDM property value: a string or a list of strings, trimmed, without blanks or
     * duplicates. The connector adds the type's scope archetype itself, so with no others the mapping returns [].
     */
    exports.buildArchetypes = function (value) {
        var values = blank(value) ? [] : (typeof value !== 'string' && isList(value) ? toArray(value) : [value]);
        var result = [];
        values.forEach(function (item) {
            if (typeof item !== 'string') {
                throw new Error('buildArchetypes: archetype names must be strings, not ' + typeof item);
            }
            var name = item.trim();
            if (name !== '' && result.indexOf(name) < 0) {
                result.push(name);
            }
        });
        return result;
    };

    /**
     * Guards a change of a type's ID property, for a managed object's onUpdate hook:
     *   require('lib/entitlementsAcceleratorPayload').onIdPropertyChange(newObject, oldObject,
     *       { type: 'user', resource: 'managed/user', idProperty: 'userName' });
     *
     * The remote ID cannot change, so this deletes the entity under its old ID and removes IDM's links for the
     * mappings that target it; implicit sync then creates the entity under its new ID.
     * @param options.connector the connector name (default 'entitlementsaccelerator')
     * @returns true when the ID property changed and the old entity was handled
     */
    exports.onIdPropertyChange = function (newObject, oldObject, options) {
        if (!newObject || !oldObject || !options || blank(options.type) || blank(options.resource) || blank(options.idProperty)) {
            return false;
        }
        var oldId = oldObject[options.idProperty];
        var newId = newObject[options.idProperty];
        if (blank(oldId) || String(oldId) === String(newId)) {
            return false;
        }
        var system = 'system/' + (options.connector || 'entitlementsaccelerator') + '/' + options.type;
        try {
            openidm['delete'](system + '/' + oldId, null);
            log('info', options.type + ' ' + options.idProperty + " changed from '" + oldId + "' to '" + newId + "': deleted " + system + '/' + oldId);
        } catch (e) {
            if (!/404|not ?found|NotFound|UnknownUid/i.test(String((e && (e.javaException || e.message)) || e))) {
                throw e;
            }
        }
        var mappings = (openidm.read('config/sync', null, null) || {}).mappings || [];
        mappings.forEach(function (mapping) {
            if (mapping.source === options.resource && mapping.target === system) {
                var filter = 'linkType eq "' + mapping.name + '" and firstId eq "' + (oldObject._id || newObject._id) + '"';
                var links = (openidm.query('repo/link', { _queryFilter: filter }, null) || {}).result || [];
                toArray(links).forEach(function (link) {
                    openidm['delete']('repo/link/' + link._id, null);
                });
            }
        });
        return true;
    };
})(typeof exports !== 'undefined' ? exports : (this.entitlementsAcceleratorPayload = {}));
