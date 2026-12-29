package org.tenshu.core.common.proxy

import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.Maybe
import org.tenshu.core.TBoolean
import org.tenshu.core.collection.list.Search
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.entity.Entity
import org.tenshu.core.id
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.Field
import org.tenshu.core.schema.baseSchema

internal class SearchImplementation : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val predicateCallstack = (params?.get(Search.Params.PREDICATE) as? TList<*>)
            ?.toList()
            ?: error("No predicate provided")

        val array = sessionContext.resolveList(caller)
            ?: error("Search must be called on a list. Caller: $caller")

        val result = walkAndSearch(
            sessionContext = sessionContext,
            items = array.toList(),
            predicateCallstack = predicateCallstack
        )

        return result as T
    }

    private fun walkAndSearch(
        sessionContext: SessionContext,
        items: List<Data>,
        predicateCallstack: List<Data>
    ): Maybe<Data> {
        for (item in items) {
            val elementWithContext = if (item is Entity<*>) {
                val dataId = sessionContext.getDataId(item)
                if (dataId != null) {
                    EntityDatabaseReference(item, dataId)
                } else item
            } else item

            // An element that is not the searched type is not tested, but is still descended into.
            if (predicateAppliesTo(item, predicateCallstack, sessionContext)) {
                val predicateResult = evaluateCallstack(
                    sessionContext = sessionContext,
                    contextData = elementWithContext as Composite,
                    callstack = predicateCallstack,
                    allowDeferring = false
                )

                if (predicateResult is TBoolean && predicateResult.get()) {
                    return Maybe.Some.create(sessionContext.context, item)
                }
            }

            // Recursive walk into nested lists
            val nestedFound = searchInNested(sessionContext, item, predicateCallstack)
            if (nestedFound is Maybe.Some<*>) {
                return nestedFound as Maybe<Data>
            }
        }

        return Maybe.Empty.create(sessionContext.context)
    }

    private fun searchInNested(
        sessionContext: SessionContext,
        item: Data,
        predicateCallstack: List<Data>
    ): Maybe<Data> {
        val dataId = sessionContext.getDataId(item)
        val elementToTraverse = if (dataId != null) {
            sessionContext.database.getData(dataId, asEntity = true) as? Composite
                ?: item as? Composite
        } else item as? Composite

        if (elementToTraverse != null) {
            val typeId =
                if (elementToTraverse is Entity<*>) elementToTraverse.type.get() else elementToTraverse.id
            val schema = sessionContext.schemaProvider.getSchema(typeId) as? CompositeSchema
            if (schema != null) {
                val allFields = collectFields(schema)
                for (fieldSchema in allFields) {
                    val fieldId = fieldSchema.id.get()
                    if (fieldSchema.type.baseSchema?.id?.get() == TList.ID) {
                        val fieldData = if (fieldSchema.isOptional.get()) {
                            elementToTraverse.getOptionalField<Data>(fieldId)
                        } else {
                            if (elementToTraverse is Entity<*>) {
                                elementToTraverse.getFieldValue<Data>(fieldId)
                            } else {
                                elementToTraverse.getField<Data>(fieldId)
                            }
                        }

                        val nestedArray = sessionContext.resolveList(fieldData)
                        if (nestedArray != null) {
                            val found = walkAndSearch(
                                sessionContext,
                                nestedArray.toList(),
                                predicateCallstack
                            )
                            if (found is Maybe.Some<*>) return found
                        }
                    }
                }
            }
        }
        return Maybe.Empty.create(sessionContext.context)
    }

    // See `docs/schema-dsl.md` §2 "Field Inheritance Invariant".
    private fun collectFields(schema: CompositeSchema): List<Field> =
        schema.values.toList()
}
