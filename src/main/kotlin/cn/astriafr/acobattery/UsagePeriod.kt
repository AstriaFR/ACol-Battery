package cn.astriafr.acobattery

import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.abs

internal fun afterCommit(offset:Float)=if(offset>0f)offset-1f else offset+1f

internal fun captionOpacity(offset:Float):Float{
    val t=((abs(abs(offset)-.5f)-.04f)/.46f).coerceIn(0f,1f)
    return t*t*(3-2*t)
}

internal fun LocalDate.periodStart(period:Int)=when(period){
    1->with(DayOfWeek.MONDAY)
    2->withDayOfMonth(1)
    else->this
}

internal fun LocalDate.periodLength(period:Int)=when(period){
    1->7
    2->lengthOfMonth()
    else->1
}

private val earliestUsage=LocalDate.of(2025,12,29)
internal fun LocalDate.adjacentPeriod(period:Int,step:Int,today:LocalDate):LocalDate?{
    val date=when(period){
        1->plusWeeks(step.toLong())
        2->plusMonths(step.toLong())
        else->plusDays(step.toLong())
    }
    // The first monthly page also contains the first three supported days.
    return date.takeIf{it<=today&&it>=earliestUsage.periodStart(period)}
}
