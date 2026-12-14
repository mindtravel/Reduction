package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile

import com.mindtravel.reduction.runtime.api.services.RoleModelSelector
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import org.json.JSONArray
import org.json.JSONObject

/** Resolves an installed model using only the supplied role's saved configuration. */
class ModelSelections(private val plugins: List<ModelPlugin>) : RoleModelSelector {
    companion object {
        fun capabilities(provider: String, model: String, base: String): ModelCapabilities {
            val declared = ModelPlugins.provider(provider) ?: return ModelCapabilities.unknown
            if (declared.inputs.isEmpty() || declared.defaultModel != model ||
                base.trimEnd('/') !in declared.officialBaseUrls) return ModelCapabilities.unknown
            return ModelCapabilities.received(declared.inputs,"preset")
        }
    }

    private fun owner(provider: ModelPlugins.Provider) =
        plugins.firstOrNull { provider.id in it.providers } ?: plugins.firstOrNull { provider.adapter in it.adapters }

    /** This is the installed catalog and saved role configuration, not a remote model-list or login probe. */
    override fun catalog(roles:Map<String,RoleModelProfile>,provider:String?):JSONObject {
        require(provider==null || provider.isNotBlank()) { "Provider must not be blank" }
        val providers=ModelPlugins.providers
        val requestedProfile=provider?.let(ModelPlugins::profile)
        val requestedCustom=provider!=null && ModelPlugins.custom(provider)!=null &&
            roles.values.any{it.plugin==provider || provider in it.apis}
        val known=provider==null || requestedProfile!=null || providers.any{it.id==provider} || requestedCustom
        val profileIds=ModelPlugins.configurable+providers.flatMap{ModelPlugins.hostedModels(it.id).keys}+
            roles.values.flatMap{it.apis.keys+it.plugin}
        val models=JSONArray();val unavailable=JSONArray()
        for((role,current) in roles)for(id in profileIds.sorted()) {
            val profile=ModelPlugins.profile(id)
            val providerId=profile?.provider?.id ?: id
            if(provider!=null && provider!=id && provider!=providerId)continue
            val saved=current.apis[id]
            val name=profile?.model ?: saved?.model.orEmpty()
            val selection=RoleModelProfile(id,current.apis)
            val resolution=ModelProfileResolver.resolve(selection)
            val reason=when {
                profile==null && saved==null->"not_installed"
                profile?.model==null && saved==null->"no_role_configuration"
                !resolution.localReady->resolution.reason
                runCatching { select(current,id,name) }.isFailure->"invalid_local_configuration"
                else->""
            }
            val row=JSONObject().put("role",role).put("provider",providerId).put("profile",id)
                .put("localReady",reason.isEmpty()).put("reason",reason)
                .put("roleDefault",current.plugin==id).put("source",if(profile?.model!=null)"installed_profile" else "saved_role_configuration")
            row.put("capabilities",capabilities(providerId,name,saved?.baseUrl.orEmpty()).toJson())
            if(name.isNotBlank())models.put(row.put("model",name)) else unavailable.put(row)
        }
        val ready=(0 until models.length()).any{models.getJSONObject(it).getBoolean("localReady")}
        return JSONObject().put("scope","installed_profiles_and_saved_role_models").put("probed",false).put("exhaustive",false)
            .put("known",known).put("available",ready).put("availabilityMeaning","local_configuration_only")
            .put("reason",if(!known)"not_installed" else if(!ready)"no_usable_local_configuration" else "")
            .put("requestedProvider",provider ?: JSONObject.NULL)
            .put("providers",JSONArray(providers.filter{provider==null || it.id==provider || it.id==requestedProfile?.provider?.id}
                .map{JSONObject().put("id",it.id).put("adapter",it.adapter)}))
            .put("models",models).put("unavailableConfigurations",unavailable)
    }
    override fun select(current:RoleModelProfile,provider:String,model:String,reasoningEffort:String?):RoleModelProfile {
        val exact=ModelPlugins.profile(provider)
        val profile=exact ?: ModelPlugins.hostedModels(provider).entries.singleOrNull { it.value==model }
            ?.key?.let(ModelPlugins::profile) ?: ModelPlugins.profile(current.plugin)?.takeIf { it.provider.id==provider }
        if(profile?.model!=null) {
            require(profile.model==model) { "Workspace model does not match the hosted profile" }
            require(reasoningEffort==null) { "This hosted adapter does not expose a reasoning-effort option" }
            return RoleModelProfile(profile.id,current.apis)
        }
        val declared=profile?.provider ?: requireNotNull(ModelPlugins.custom(provider)) {
            "Workspace model provider is not installed or has no matching profile: "+provider
        }
        val id=profile?.id ?: declared.id
        val api=requireNotNull(current.apis[id]) { "No role-specific API configuration for "+id }
        val options=api.pluginOptions.fieldsFor(declared.id)
        reasoningEffort?.let { effort->
            require(effort in declared.reasoningEfforts) {
                "The selected Reduction adapter does not support this reasoning effort"
            }
            options.put("reasoning_effort",effort)
        }
        return RoleModelProfile(id,current.apis+(id to api.copy(model=model,
            pluginOptions=ModelPluginOptions(declared.id,options)))).also {
            check(!it.missingApi()) { "Workspace model override is not configured: "+ModelProfileResolver.resolve(it).reason }
            owner(declared)?.validateOptions(declared.id,it.api()!!.pluginOptions)
        }
    }
}
