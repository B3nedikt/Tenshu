package org.tenshu.inference.client.impl

import org.tenshu.core.Data
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.impl.OperationDto
import org.tenshu.core.common.impl.OperationRo
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestChain
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.toType
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTString
import org.tenshu.inference.AvailableModel
import org.tenshu.inference.AvailableModels
import org.tenshu.inference.CancelModelDownload
import org.tenshu.inference.DeleteModel
import org.tenshu.inference.StartMediaIndexPass
import org.tenshu.inference.DownloadModel
import org.tenshu.inference.InstalledModel
import org.tenshu.inference.InstalledModels
import org.tenshu.inference.ModelDownloadUnderWay
import org.tenshu.inference.ModelDownloads

/**
 * IN-2c's four client halves. ⚠ The RO turns a call into a params map on the chain; registering the
 * operation schema in `-common` alone leaves each of these resolvable and **uncallable**.
 */
internal class AvailableModelsRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), AvailableModels {

    override fun availableModels(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject<TList<AvailableModel>>(
            type = listType(AvailableModel.Schema),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

internal class InstalledModelsRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), InstalledModels {

    override fun installedModels(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject<TList<InstalledModel>>(
            type = listType(InstalledModel.Schema),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

internal class DownloadModelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), DownloadModel {

    override fun downloadModel(modelId: String, allowsCellular: Boolean): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    DownloadModel.Params.MODEL_ID to modelId.toTString(context),
                    DownloadModel.Params.ALLOWS_CELLULAR to allowsCellular.toTBoolean(context),
                ),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject<InstalledModel>(
            type = InstalledModel.Schema.toType(),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

internal class CancelModelDownloadRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), CancelModelDownload {

    override fun cancelModelDownload(modelId: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(CancelModelDownload.Params.MODEL_ID to modelId.toTString(context)),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

internal class ModelDownloadsRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), ModelDownloads {

    override fun modelDownloads(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject<TList<ModelDownloadUnderWay>>(
            type = listType(ModelDownloadUnderWay.Schema),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

internal class DeleteModelRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), DeleteModel {

    override fun deleteModel(modelId: String): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(DeleteModel.Params.MODEL_ID to modelId.toTString(context)),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

/**
 * §34 — "Index my photos now".
 *
 * ⚠ No params: the pass indexes what consent allows on this device, and everything it needs is
 * proxy-side state. The result is `Data` because the op answers *started*, never a value.
 */
internal class StartMediaIndexPassRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), StartMediaIndexPass {

    override fun startMediaIndexPass(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

/** `drive-content-search.md` §17 — "Index my documents now". No params, for [StartMediaIndexPassRo]'s reason. */
internal class StartDocumentIndexPassRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), org.tenshu.inference.StartDocumentIndexPass {

    override fun startDocumentIndexPass(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject<Data>(
            type = Data.Schema.toType(),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

internal class SetUpFeaturesRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), org.tenshu.inference.SetUpFeatures {

    override fun setUpFeatures(capabilityIds: List<String>, allowsCellular: Boolean): RequestObject {
        val nextChain = requestChain.addArray(
            OperationDto(
                params = mapOf(
                    org.tenshu.inference.SetUpFeatures.Params.CAPABILITIES to
                        capabilityIds.joinToString(org.tenshu.inference.SetUpFeatures.SEPARATOR).toTString(context),
                    org.tenshu.inference.SetUpFeatures.Params.ALLOWS_CELLULAR to allowsCellular.toTBoolean(context),
                ),
                schema = schema,
            )
        )
        return context.roProvider().createRequestObject<TList<org.tenshu.inference.FeatureSetupState>>(
            type = listType(org.tenshu.inference.FeatureSetupState.Schema),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}

internal class FeatureSetupsRo(
    requestChain: RequestChain,
    context: TContext,
) : OperationRo(requestChain, context), org.tenshu.inference.FeatureSetups {

    override fun featureSetups(): RequestObject {
        val nextChain = requestChain.addArray(OperationDto(params = emptyMap(), schema = schema))
        return context.roProvider().createRequestObject<TList<org.tenshu.inference.FeatureSetupState>>(
            type = listType(org.tenshu.inference.FeatureSetupState.Schema),
            requestChain = nextChain,
            context = context,
        ) as RequestObject
    }
}
