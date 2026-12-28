package cn.astriafr.acobattery

import java.time.LocalDate
import kotlin.math.*

/** The plot and its captions are prepared together. Only the plot travels horizontally. */
internal class BarPage(
    val values:LongArray,
    val stacks:List<LongArray> = emptyList(),
    firstDay:LocalDate?=null,
    val color:Int?=null,
    ticks:List<String>?=null,
    aggregateHours:Boolean=false,
    val bind:()->Unit
){
    val size=values.size
    private val hours=if(size==24){
        if(aggregateHours)max(1,ceil((values.maxOrNull()?:0)/3600000.0).toInt()) else 1
    }else max(3,ceil((values.maxOrNull()?:0)/10800000.0).toInt()*3)
    val maximum=hours*3600000f
    val labels=ticks?:List(4){if(size==24)(hours*(60-it*20)).toString() else (hours*(3-it)/3).toString()}
    val dates=List(size){i->
        when{
            size==7->firstDay!!.plusDays(i.toLong()).dayOfMonth
            size==24->if(i==23||i%3==0)i else null
            i==0||i==size-1||(i+1)%5==0&&i<size-2->i+1
            else->null
        }?.toString()?.padStart(2,'0')
    }
}

/** Keep just the visible period and its immediate destinations. A turn never
 * replaces the visible plot with a placeholder, even on a cold cache miss. */
internal class BarPager<K:Any,T:Any>(
    private val graph:Bars,
    private val adjacent:(K,Int)->K?,
    private val extra:(K)->List<K> = {emptyList()},
    private val fetch:(K)->()->T,
    private val prepare:(K,T)->BarPage,
    private val selected:(K)->Unit
){
    private var current:K?=null
    private val pages=mutableMapOf<K,BarPage>()
    private val requests=mutableMapOf<K,Int>()
    private var serial=0
    // A zero direction is a same-period metric selection, never a horizontal turn.
    private var waiting:Pair<K,Int>?=null
    private var refresh:K?=null
    init{
        graph.preview={dir->current?.let{adjacent(it,dir)}?.let{pages[it]}}
        graph.swipe={dir->move(dir)}
        graph.idle={
            val pending=waiting
            if(pending!=null&&pending.second==0&&pending.first in pages&&!graph.interacting){
                move(0,pending.first)
            }
            val target=refresh
            if(target!=null&&!graph.interacting&&waiting==null){refresh=null;reset(target)}
        }
    }
    private fun request(key:K,update:Boolean=false){
        if(!update&&(key in pages||key in requests))return
        val ticket=++serial
        requests[key]=ticket
        val read=fetch(key)
        graph.ui.database({runCatching(read)}){result->
            if(requests[key]!=ticket)return@database
            requests.remove(key)
            if(update&&(graph.interacting||waiting!=null)){
                refresh=current
                return@database
            }
            val page=result.mapCatching{prepare(key,it)}.getOrElse{
                if(key==current||key==waiting?.first){
                    waiting=null;graph.bounce();graph.ui.fail(it)
                }
                return@database
            }
            pages[key]=page
            when{
                key==current->{graph.show(page);warm(key)}
                key==waiting?.first->move(waiting!!.second,key)
                else->graph.invalidate()
            }
        }
    }
    private fun warm(key:K){
        val window=linkedSetOf(key)
        adjacent(key,-1)?.let(window::add)
        adjacent(key,1)?.let(window::add)
        window.addAll(extra(key))
        pages.keys.retainAll(window)
        requests.keys.retainAll(window)
        window.forEach(::request)
    }
    fun reset(key:K,initial:T?=null){
        if(graph.interacting||waiting!=null){refresh=key;return}
        refresh=null
        if(current==key&&key in pages){
            // Keep a drawable window during refresh. Never replace it with a blank page.
            // Drop unfinished prefetches: warm() must rebuild those neighbors using
            // the same record snapshot and hourly axis as the refreshed page.
            requests.clear()
            val visible=pages.keys.toList()
            visible.forEach{request(it,update=true)}
        }else{
            requests.clear();pages.clear()
            current=key
            if(initial!=null){
                val page=prepare(key,initial)
                pages[key]=page
                graph.show(page)
                request(key,update=true)
                warm(key)
            }else request(key)
        }
    }
    fun invalidate(key:K){
        if(key!=current&&key !in pages&&key !in requests)return
        if(graph.interacting||waiting!=null){refresh=current;return}
        request(key,update=key in pages)
    }
    // False only before the caller has supplied an initial period.
    fun selectInPlace(change:(K)->K):Boolean{
        val from=current?:return false
        if(!graph.turning){
            graph.ui.dismissUsage()
            move(0,change(from))
        }
        return true
    }
    private fun move(direction:Int,destination:K?=null){
        val from=current?:return
        if(graph.turning)return
        val inPlace=direction==0
        if(!inPlace&&from !in pages){graph.bounce();return}
        val key=destination?:adjacent(from,direction)
        if(key==null||key==from){
            waiting=null
            if(inPlace)graph.idle() else graph.bounce()
            return
        }
        val next=pages[key]
        if(next==null||inPlace&&graph.interacting){
            waiting=key to direction
            if(!inPlace)graph.bounce()
            request(key)
            return
        }
        waiting=null
        fun commit(){
            current=key
            if(refresh!=null)refresh=key
            selected(key)
            warm(key)
        }
        if(inPlace){
            graph.show(next)
            commit()
            graph.idle()
        }else graph.turn(direction,next,::commit)
    }
}
