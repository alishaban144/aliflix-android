package com.aliflix.app.talk

import org.json.JSONObject

internal data class TalkPresentation(val cards:List<TalkTitleCard>,val speechText:String)

/** The model chooses from catalogue identities, never a parallel list of
 * spoken names. Cards and their short narration are derived in one commit. */
internal fun talkPresentation(pool:List<TalkTitleCard>,args:JSONObject,count:Int=3,natural:Boolean=false):TalkPresentation {
    val picks=args.getJSONArray("picks")
    require(picks.length()==minOf(count.coerceIn(1,16),pool.size)&&picks.length()>0){"Choose requestedCount returned keys, or all if fewer."}
    val rows=(0 until picks.length()).map{picks.getJSONObject(it)}
    val cards=rows.map{row->requireNotNull(pool.firstOrNull{it.key==row.getString("key")}){"Use only returned catalogue keys."}}
    require(cards.distinctBy{it.key}.size==cards.size){"Choose distinct titles."}
    if(natural){
        val narration=args.getString("narration").trim().replace(Regex("\\s+")," ")
        // A short catalogue title such as Her/It/Up is also ordinary speech.
        // Do not reject a valid sentence merely for containing that pronoun.
        val alternatives=pool.filterNot{it in cards}.filter{other->
            other.title.length>3||Regex("(?i)(?:try|watch|recommend)\\s+"+Regex.escape(other.title)+"\\b|[\"“]"+Regex.escape(other.title)+"[\"”]").containsMatchIn(narration)
        }
        require(narration.length in 20..1800&&talkAnswerNamesAllTitles(narration,cards,alternatives)){"Compose a natural recommendation answer naming all selected titles, and no unselected alternatives."}
        return TalkPresentation(cards,narration)
    }
    val text=cards.mapIndexed{index,card->
        val reason=rows[index].getString("reason").trim().replace(Regex("\\s+")," ").trimEnd('.','!','?')
        require(reason.isNotBlank()&&reason.length<=100&&reason.split(' ').size<=12){"Use a brief 4-7 word reason."}
        val ambiguous=pool.count{it.title.equals(card.title,true)}>1
        card.title+(if(ambiguous&&card.year.isNotBlank())" (${card.year})" else "")+": "+reason+"."
    }.joinToString(" ")
    return TalkPresentation(cards,text)
}
