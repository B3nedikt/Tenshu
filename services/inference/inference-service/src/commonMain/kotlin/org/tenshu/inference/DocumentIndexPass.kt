package org.tenshu.inference

import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.trait.HeadlessSafe
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * One scheduled run of the document pass (`drive-content-search.md` CS-D3, §10.5 option 3): walk
 * the realm's documents, extract what is new, fold it into this device's text index.
 *
 * ⚠ Its own operation, not a stage of [MediaIndexPass]: the image pass's runner, bar and progress
 * all mean "photographs", and a device may search its documents with no image model at all. The
 * two never run at once — they share one pass slot in Control's graph.
 *
 * ⚠ `HeadlessSafe`: dispatched by the scheduler with no receiver, no params and no client.
 */
object DocumentIndexPass {

    const val ID = "tenshu/inference/system/documentIndexPass"

    val Schema: OperationSchema = operation(
        id = ID,
        traits = listOf(
            IoOperation.Schema,
            TerminalOperation.Schema,
            HeadlessSafe.Schema,
        ),
    )
}
